/**
 * Rules for what git prints. Those in `tidyGit` name lines that nothing else prints, so they are
 * also safe in the output of a longer script that runs git somewhere.
 */
import { capLines, foldPaths, onRuns } from "./outputLines.js";

/** `git` with the options that can stand before the subcommand. */
export const GIT = String.raw`(?:git|yadm)(?: (?:-C|-c) (?:"[^"]*"|'[^']*'|\S+)| -[pP]| --[\w-]+(?:=\S+)?)*`;

const PROGRESS = new RegExp(
  [
    String.raw`^(?:remote: )?(?:(?:Enumerating|Counting|Compressing|Writing|Receiving|Finding|Unpacking) (?:objects|sources)|Resolving deltas|Updating files|Filtering content|Checking out files|(?:Down|Up)loading LFS objects): `,
    String.raw`^(?:remote: )?Total \d+ \(delta \d+\), reused \d`,
    String.raw`^(?:Delta compression using |Checking connectivity\.\.\.|Auto packing the repository|remote:\s*$)`,
  ].join("|")
);

const LINE_ENDINGS =
  /^warning: (?:in the working copy of '(.+)', (\w+ will be replaced by \w+) the next time Git touches it|(\w*LF will be replaced by \w*LF) in (.+?)\.?)$/;
const LINE_ENDINGS_2 = /^The file will have its original line endings in your working directory\.?$/;
const NAMED_FILES = 3;

/** One warning per kind of line ending instead of one per file. */
function foldLineEndings(lines: string[]): string[] {
  const warnings = new Map<string, Set<string>>();
  const out: Array<string | { what: string; files: Set<string> }> = [];
  for (const l of lines) {
    const m = LINE_ENDINGS.exec(l);
    if (!m) {
      if (!LINE_ENDINGS_2.test(l)) out.push(l);
      continue;
    }
    const what = m[2] ?? m[3];
    let files = warnings.get(what);
    if (!files) {
      warnings.set(what, (files = new Set()));
      out.push({ what, files });
    }
    files.add(m[1] ?? m[4]);
  }
  return out.map((l) => {
    if (typeof l === "string") return l;
    const some = Array.from(l.files).slice(0, NAMED_FILES).join(", ");
    return `warning: ${l.what} the next time Git touches ${l.files.size > NAMED_FILES ? `${l.files.size} files (${some}, ...)` : some}`;
  });
}

/** Rows of a state and a path, grouped by state and folder. */
const byState = (label: (state: string) => string) => (rows: RegExpExecArray[]) => {
  const states = new Map<string, string[]>();
  for (const [, state = "", file] of rows) {
    const list = states.get(state) ?? [];
    states.set(state, list);
    list.push(file);
  }
  return Array.from(states).flatMap(([state, list]) => foldPaths(list).map((l) => label(state) + l));
};

/** `git remote -v` names every address twice. */
function foldRemotes(rows: RegExpExecArray[]): string[] {
  const uses = new Map<string, string[]>();
  for (const [, remote, use] of rows) uses.set(remote, [...(uses.get(remote) ?? []), use]);
  return Array.from(uses, ([remote, use]) => (use.length > 1 ? remote : `${remote} (${use[0]})`));
}

/** `git blame`: the commit once above its lines. */
function foldBlame(rows: RegExpExecArray[]): string[] {
  let last = "";
  return rows.flatMap(([, hash, file, author, date, n, code]) => {
    const commit = [hash, file, author, date].filter(Boolean).join(" ");
    const row = ` ${n}:${code}`;
    if (commit === last) return [row];
    last = commit;
    return [commit, row];
  });
}

const COMMIT = /^commit ([0-9a-f]{9})[0-9a-f]{31}( \(.+\))?$/;

/** `commit`, `Author:` and `Date:` on one line. */
function foldLogHeaders(lines: string[]): string[] {
  const out: string[] = [];
  for (let i = 0; i < lines.length; i++) {
    const commit = COMMIT.exec(lines[i]);
    const next = commit && lines[i + 1]?.startsWith("Merge: ") ? i + 2 : i + 1;
    const author = commit && /^Author: +(.+?)(?: <.*>)?$/.exec(lines[next] ?? "");
    const date = author && /^Date: +(.+?)(?: [+-]\d{4})?$/.exec(lines[next + 1] ?? "");
    if (!commit || !date) {
      out.push(lines[i]);
      continue;
    }
    out.push(`commit ${commit[1]}${commit[2] ?? ""} ${date[1]} ${author[1]}`);
    i = next + 1;
  }
  return out;
}

/** The lines between `diff --git` and the first change repeat its two paths. */
function dropDiffHeaders(lines: string[]): string[] {
  let inHeader = false;
  return lines.filter((l) => {
    if (l.startsWith("diff --git ")) inHeader = true;
    else if (inHeader && !/^(?:index|---|\+\+\+|new|deleted|old|similarity|dissimilarity|rename|copy) /.test(l)) inHeader = false;
    return !(inHeader && /^(?:index [0-9a-f]+\.\.|--- (?:"?a\/|\/dev\/null)|\+\+\+ (?:"?b\/|\/dev\/null)|(?:rename|copy) (?:from|to) )/.test(l));
  });
}

/** Rows and advice of the long `git status`, which stash, merge and rebase print as well. */
const STATUS_ROW =
  /^\t(new file|modified|deleted|renamed|copied|typechange|both (?:modified|added|deleted)|(?:added|deleted) by (?:us|them)):\s+(\S+)$/;
const STATUS_ADVICE = /^\s+\(use "git .*\)$|^(?:no changes|nothing) added to commit .*\(use "git /;

/** Shorter layout for the parts of a script's output that certainly come from git. */
export function tidyGit(command: string, printed: string[]): string[] {
  let lines = foldLineEndings(printed.filter((l) => !PROGRESS.test(l) && !STATUS_ADVICE.test(l)));
  lines = onRuns(lines, STATUS_ROW, byState((s) => `\t${s}: `));
  if (/\b(?:diff|show|log|stash)\b/.test(command)) lines = dropDiffHeaders(foldLogHeaders(lines));
  if (/\bstatus\b/.test(command)) {
    lines = onRuns(lines, /^( [MTD]|[MTADRC][ MTD]|\?\?|!!|[ADU]{2}) ([^\s"]+)$/, byState((s) => `${s} `));
  }
  if (/--name-status\b|\b(?:reset|checkout|switch)\b/.test(command)) {
    lines = onRuns(lines, /^([MTADU])\t([^\s"]+)$/, byState((s) => `${s}\t`));
  }
  if (/\b(?:rm|add)\b/.test(command)) {
    lines = onRuns(lines, /^(rm|add|remove) '([^\s']+)'$/, byState((s) => `${s} `));
  }
  if (/\bremote\b/.test(command)) lines = onRuns(lines, /^(\S+\t\S+) \((fetch|push)\)$/, foldRemotes);
  if (/\bblame\b/.test(command)) {
    lines = onRuns(lines, /^(\^?[0-9a-f]{7,40}) (?:(\S+) +)?\((.+?) +(\d{4}-\d\d-\d\d) [\d:]{8} [+-]\d{4} +(\d+)\)(.*)$/, foldBlame);
  }
  if (/\bbranch\b/.test(command)) {
    lines = onRuns(lines, /^()  ((?:remotes\/)?[\w.-]+\/\S+)$/, byState(() => "  "))
      .map((l) => (/^[* +] \S+ {2,}[0-9a-f]{7,} /.test(l) ? l.replace(/(?<=\S) {2,}/, " ") : l));
  }
  if (/--(?:stat|compact-summary)\b|\b(?:merge|pull|stash|am|apply|rebase|cherry-pick|revert|bisect)\b/.test(command)) {
    lines = onRuns(lines, /^ (\S+) +\| +(\d+) ?(\+*)(-*)$/, (rows) =>
      foldPaths(
        rows.map(([, file, n, plus, minus]) => `${file} ${n} ${plus && "+"}${minus && "-"}`.trimEnd()),
        { separator: ", " }
      ).map((l) => ` ${l}`)
    );
  }
  // What commit, merge, pull and fetch report.
  lines = onRuns(lines, /^ (create|delete) mode \d+ (\S+)$/, byState((s) => ` ${s}d `));
  lines = onRuns(lines, /^ \* \[new (branch|tag)\] +(?:\S+) +-> (\S+)$/, byState((s) => ` * [new ${s}] `));
  lines = onRuns(lines, /^ - \[(deleted)\] +(?:\(none\) +-> )?(\S+)$/, byState((s) => ` - [${s}] `));
  return lines.map((l) =>
    /^ [ +*=!-] (?:\[[^\]]+\]|[0-9a-f]{7,}\.{2,3}[0-9a-f]{7,}) +\S+ +-> \S/.test(l) ? l.replace(/(?<=\S) {2,}/g, " ") : l
  );
}

/** These run the project's hooks, which may print a whole test run. */
const RUNS_HOOKS = /\b(?:commit|push|merge|pull|rebase|am|cherry-pick|revert)\b/;

/** What git says after commit, push, pull, switch and the like, without its advice. */
export function compactGit(command: string, lines: string[]): string[] {
  let advice = false;
  const kept = compactGitStatus(command, lines).filter((l) => {
    if (/^You are in 'detached HEAD' state\./.test(l)) advice = true;
    const drop = advice || /^hint:/.test(l) || PASSED_HOOK.test(l);
    if (/advice\.detachedHead to false$/.test(l)) advice = false;
    return !drop;
  });
  if (/\bbranch\b/.test(command)) return onRuns(kept, /^ {2}([^\s/]+)$/, (rows) => [`  ${rows.map((r) => r[1]).join(" ")}`]);
  return RUNS_HOOKS.test(command) ? capLines(kept) : kept;
}

/** Checks that pre-commit or lint-staged run before a commit, and that found nothing. */
export const PASSED_HOOK = /\.{3,}(?:\(no files to check\))?(?:Passed|Skipped)$|^\[(?:STARTED|COMPLETED)\] /;

export function compactGitStatus(command: string, lines: string[]): string[] {
  const short = tidyGit(command, lines)
    .filter((l) => l !== "")
    .map((l) =>
      l
        .replace(/^Changes to be committed:$/, "Staged:")
        .replace(/^Changes not staged for commit:$/, "Not staged:")
        .replace(/^Your branch is up to date with '(.+)'\.$/, "Up to date with $1")
        .replace(/^\t(?:([a-z ]+):\s+)?/, (_, state?: string) => (state ? ` ${state}: ` : " "))
    );
  return onRuns(short, /^ (?:([a-z][a-z ]+): )?([^\s:]+)$/, byState((s) => (s ? ` ${s}: ` : " ")));
}

export function compactGitLog(command: string, lines: string[]): string[] {
  const folded = tidyGit(command, lines);
  const isCommit = (l: string) => /^commit [0-9a-f]{9} /.test(l);
  // --oneline and custom formats are short already; with -p or --stat the caller asked for the details.
  if (!folded.some(isCommit) || !folded.every((l) => l === "" || isCommit(l) || l.startsWith("    "))) return folded;
  const out: string[] = [];
  let needsSubject = false;
  for (const l of folded) {
    if (isCommit(l)) out.push(l.slice(7));
    else if (needsSubject && l !== "") out[out.length - 1] += `: ${l.trim()}`;
    needsSubject = isCommit(l) || (needsSubject && l === "");
  }
  return out;
}

const GENERATED_FILE =
  /(?:package-lock\.json|yarn\.lock|pnpm-lock\.yaml|Cargo\.lock|poetry\.lock|uv\.lock|go\.sum|\.min\.(?:js|css)|\.map)$/;

export function compactGitDiff(command: string, lines: string[]): string[] {
  const out: string[] = [];
  let hidden = 0;
  let hiding = false;
  const flush = () => {
    if (hidden > 0) out.push(`(${hidden} lines of a generated file left out)`);
    hidden = 0;
  };
  for (const line of tidyGit(command, lines)) {
    if (line.startsWith("diff --git ")) {
      flush();
      hiding = GENERATED_FILE.test(line);
      out.push(line);
    } else if (hiding) hidden++;
    else out.push(line);
  }
  flush();
  return out;
}
