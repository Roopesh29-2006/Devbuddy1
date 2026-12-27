/** The result of a pull request's check for people. Much of it was written by whoever opened the pull request. */
import type { SecurityFinding } from "@ctx-compile/contract";
import { holeName, topicName } from "./names.js";
import type { PullCheck } from "./pullRequest.js";

/** Finds the comment of the last run again. */
export const PULL_MARKER = "<!-- safebuddy-pull-request -->";
const MAX_SHOWN = 20;
const MAX_ANSWER = 600;

const longest = (text: string, of: RegExp) => Math.max(0, ...[...text.matchAll(of)].map((m) => m[0].length));
/** Inline code that its text cannot leave. */
const code = (text: string): string => {
  const line = text.replace(/\s+/g, " ").slice(0, 300);
  const ticks = "`".repeat(longest(line, /`+/g) + 1);
  return ticks.length > 1 ? `${ticks} ${line} ${ticks}` : `${ticks}${line}${ticks}`;
};
const block = (text: string): string => {
  const ticks = "`".repeat(Math.max(3, longest(text, /`+/g) + 1));
  return `${ticks}text\n${text.length > MAX_ANSWER ? `${text.slice(0, MAX_ANSWER)} ...` : text}\n${ticks}`;
};
/** Plain words: no links, pictures, headings, HTML or names that send somebody a message. */
const words = (text: string): string => {
  const parts = text.replace(/\s+/g, " ").split("`");
  const plain = (s: string) => s.replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/[\\[\]*_~|#!]/g, "\\$&").replace(/@/g, "@\u200b").replace(/:\/\//g, ":\u200b//").replace(/www\./gi, "$&\u200b");
  // SafeBuddy writes names in `backticks`; an odd number of them is somebody else's.
  if (parts.length % 2 === 0) return plain(parts.join("'"));
  return parts.map((p, i) => (i % 2 ? code(p) : plain(p))).join("");
};
const sentence = (text: string) => `${text.charAt(0).toUpperCase()}${text.slice(1)}.`;
const plural = (n: number, what: string) => `${n} ${what}${n === 1 ? "" : "s"}`;

/** Keys and libraries carry the file in their name already. */
const place = (f: SecurityFinding) => `${code(f.page)}${!f.file ? "" : f.page.includes(f.file) ? (f.line ? `, line ${f.line}` : "") : ` in ${code(`${f.file}${f.line ? `:${f.line}` : ""}`)}`}`;

function hole(f: SecurityFinding): string {
  const p = f.proof;
  return [
    `### ${holeName(f.check)}`,
    place(f),
    words(sentence(f.reason)),
    ...(p ? [`**Proof:** ${words(p.as)} sent ${code(p.request)} and got status ${p.status}${p.answer ? ":" : "."}`, ...(p.answer ? [block(p.answer)] : [])] : []),
    ...(p?.rightUser ? [`To compare: ${words(p.rightUser)}.`] : []),
  ].join("\n\n");
}

const few = <T>(all: T[], show: (item: T) => string, between: string) => [...all.slice(0, MAX_SHOWN).map(show), ...(all.length > MAX_SHOWN ? [`... and ${all.length - MAX_SHOWN} more`] : [])].join(between);
const lines = (all: SecurityFinding[]) => few(all, (f) => `- ${topicName(f.check)}, ${place(f)}: ${words(f.reason)}`, "\n");

export function pullText(r: PullCheck): string {
  const holes = r.opened.length + r.maybeOld.length;
  const title = {
    BLOCKED: `this pull request ${r.opened.length > 0 ? "opens" : "has"} ${plural(r.opened.length || holes, "security hole")}`,
    "NO NEW HOLE": "no new hole was proven",
    "NOT CHECKED": "this pull request could not be checked",
  }[r.verdict];
  const parts = [
    PULL_MARKER,
    `## SafeBuddy: ${title}`,
    `**${r.verdict}.** ${r.attacked ? `Both versions of the app were attacked in the same way: ${plural(r.checks, "check")}, and ${r.notChecked} of them could not run.` : "Only keys and libraries were compared."} Compared ${code(r.base.slice(0, 7))} with ${code(r.head.slice(0, 7))}.`,
  ];
  if (r.problem) {
    const [first, ...rest] = r.problem.split("\n");
    parts.push(`The app was not attacked: ${words(first)}`, ...(rest.length > 0 ? [block(rest.join("\n"))] : []));
  }
  if (r.opened.length > 0) parts.push(few(r.opened, hole, "\n\n"));
  if (r.maybeOld.length > 0) parts.push("## Proven, but maybe not new", "The version before could not be tested for these.", few(r.maybeOld, hole, "\n\n"));
  if (holes > 0) parts.push("In Claude, on this branch: *Use SafeBuddy on this project and fix these holes.* If one of them is meant to be open, a person can still merge.");
  if (r.possible.length > 0) parts.push("### A person should look at these", lines(r.possible));
  if (r.lost.length > 0) parts.push("### No longer tested", "These could be tested before this change:", lines(r.lost));
  if (r.closed.length > 0) parts.push(`### Closed or gone\n\n${few(r.closed, (f) => `- ${topicName(f.check)}, ${place(f)}`, "\n")}`);
  if (r.stillOpen > 0) parts.push(`${plural(r.stillOpen, "hole")} ${r.stillOpen === 1 ? "was" : "were"} open before this change and still ${r.stillOpen === 1 ? "is" : "are"}. They are not described here, because others may read this. To see them, run SafeBuddy on your computer.`);
  if (r.notes.length > 0) parts.push(r.notes.map((n) => (n.includes("\n") ? block(n) : words(n))).join("\n\n"));
  parts.push(`<details><summary>What SafeBuddy cannot check yet</summary>\n\n${[...(r.attacked ? [] : ["everything that needs the running app"]), ...r.notCovered].map((n) => `- ${words(n)}`).join("\n")}\n\n</details>`);
  return `${parts.join("\n\n")}\n`;
}
