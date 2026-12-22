/** Rules for what the GitHub and GitLab command lines (gh, glab) print when no person is watching. */
import { capLines, collapseBlank } from "./outputLines.js";

/** Fields of `gh pr view` and the like that say nothing. */
const EMPTY_FIELD =
  /^(?:labels|assignees|reviewers|projects|milestone|comments|auto-merge|association|description):$|^(?:auto-merge:\tdisabled|(?:edited|draft|prerelease):\tfalse|(?:status|association):\tnone)$/;

/** Nothing but badges, images or layout tags. */
const DECORATION =
  /^\s*(?:(?:\[!\[[^\]]*\]\([^)]*\)\]\([^)]*\)|!\[[^\]]*\]\([^)]*\)|<\/?(?:img|picture|source|details|div|p|br|hr|center|sub|sup)\b[^>]*>)\s*)+$/;

/** A page: its fields, then text that people or bots wrote. Code blocks stay as they are. */
function compactPage(lines: string[]): string[] {
  const out: string[] = [];
  let fence = "";
  let inComment = false;
  for (const line of lines) {
    const mark = /^\s*(```+|~~~+)/.exec(line)?.[1] ?? "";
    if (!inComment && mark && (!fence || mark.startsWith(fence))) fence = fence ? "" : mark;
    else if (!fence) {
      let text = line;
      if (inComment) {
        const end = text.indexOf("-->");
        if (end < 0) continue;
        text = text.slice(end + 3);
        inComment = false;
      }
      text = text.replace(/<!--[^]*?-->/g, "");
      const open = text.indexOf("<!--");
      if (open >= 0) {
        inComment = true;
        text = text.slice(0, open);
      }
      if (EMPTY_FIELD.test(text) || DECORATION.test(text) || (text.trim() === "" && line.trim() !== "")) continue;
      out.push(text);
      continue;
    }
    out.push(line);
  }
  return capLines(collapseBlank(out));
}

/** With --watch the whole report is printed again and again; only the last one counts. */
function lastReport(lines: string[]): string[] {
  return lines.slice(lines.map((l) => /^Refreshing (?:run|checks) status every /.test(l)).lastIndexOf(true) + 1);
}

/** `gh pr checks`: name, state, duration, link. Everything that did not pass stays in full. */
function compactChecks(lines: string[]): string[] {
  const names: Record<string, string[]> = { pass: [], skipping: [] };
  const rest = lastReport(lines).filter((l) => {
    const [name, state] = l.split("\t");
    names[state]?.push(name);
    return !(state in names);
  });
  return [...rest, ...Object.entries(names).flatMap(([state, n]) => (n.length ? [`${state} (${n.length}): ${n.join(", ")}`] : []))];
}

/** `gh run view` without the steps that passed or were skipped. */
const compactRun = (lines: string[]): string[] => lastReport(lines).filter((l) => !/^\s+[✓-] /.test(l));

/**
 * A CI job's log without the job, the step and the time in front of every line (GitHub), or the
 * section marks (GitLab). The step is named once above its lines.
 */
export function plainCiLog(lines: string[]): string[] {
  let last = "";
  return lines.flatMap((line) => {
    if (/^section_(?:start|end):\d+:/.test(line)) return [];
    const m = /^([^\t]+)\t([^\t]*)\t\uFEFF?(?:\d{4}-\d\d-\d\dT[\d:.]+Z ?)?(.*)$/.exec(line);
    if (!m) return [line];
    const step = `== ${m[1]} / ${m[2]}`;
    const text = m[3] === "##[endgroup]" ? [] : [m[3]];
    if (step === last) return text;
    last = step;
    return [step, ...text];
  });
}

export function compactGitHub(command: string, lines: string[]): string[] {
  if (/^gh pr checks\b/.test(command)) return compactChecks(lines);
  if (/^gh run\b/.test(command)) return compactRun(lines);
  return compactPage(lines);
}

/** JSON without layout. Numbers and texts stay exactly as printed. */
const withoutLayout = (json: string): string => json.replace(/("(?:[^"\\]|\\.)*")|\s+/g, "$1");

/** What the GitHub and GitLab APIs add to every object: links to other API pages, and internal ids. */
const API_EXTRA = /^(?:node_id|gravatar_id|avatar_url|_links|site_admin|user_view_type|performed_via_github_app)$/;
const isApiLink = (key: string, value: unknown) =>
  key.endsWith("_url") && typeof value === "string" && /^https:\/\/[^/]+\/(?:api\/v\d|repos|users|orgs|teams|notifications)\b|\{[/?]/.test(value);

/** A command's JSON on one line, or null when the output is not one JSON value. `complete`: only layout went. */
export function compactJson(command: string, raw: string): { text: string; complete: boolean } | null {
  let value: unknown;
  try {
    value = JSON.parse(raw);
  } catch {
    return null;
  }
  if (typeof value !== "object" || value === null) return null;
  // Longer numbers would be rounded by reading and writing them again.
  const chosen = !/^(?:gh|glab) api\b/.test(command) || / (?:--jq|-q|--template|-t)\b/.test(command);
  if (chosen || /[:[,]\s*-?\d{16,}/.test(raw)) return { text: withoutLayout(raw), complete: true };
  const text = JSON.stringify(value, (key, v) => (API_EXTRA.test(key) || isApiLink(key, v) ? undefined : v));
  return { text, complete: false };
}
