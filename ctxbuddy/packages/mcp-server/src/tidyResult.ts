/**
 * Makes the answer of any tool shorter before Claude reads it: first the rules for this kind of
 * output, then what the chat already shows. Used by the hook, and by `audit` to replay old chats.
 */
import { compressOutput, type OutputFilter } from "@ctx-compile/compiler/output";
import { foldRepeats, newWindow } from "@ctx-compile/compiler/repeats";
import type { ChatMemory } from "./chatMemory.js";

/** Test and build results are short already, and "the same as before" would hide that a test still fails. */
const NEVER_FOLDED = new Set(["test", "build", "install", "git-status", "git"]);
const MIN_CHARS = 600;

export interface Tidied {
  text: string;
  /** What shortened it, for the report; null when nothing did. */
  kind: string | null;
  /** False when lines were left out that the chat does not show elsewhere. */
  complete: boolean;
  /** The text after the rules and before the repeats were taken out, to count both apart. */
  ruled: string;
  folded: boolean;
}

/** A short name for one call, to notice when it is made again. */
export function callKey(tool: string, input: Record<string, unknown>): string {
  const what = tool === "Read" ? String(input.file_path ?? "") : JSON.stringify(input.command ?? input);
  return `${tool}:${what}`.replace(/\s+/g, " ").slice(0, 300);
}

/** The call as Claude knows it, short enough for a note. */
export function callLabel(tool: string, input: Record<string, unknown>): string {
  const file = typeof input.file_path === "string" ? input.file_path.split(/[\\/]/).slice(-2).join("/") : "";
  const what = String(input.command ?? (file || (input.pattern ?? input.task ?? "")))
    .replace(/[\s[\]]+/g, " ")
    .trim();
  const name = /^(?:Bash|PowerShell)$/.test(tool) ? "" : `${tool.split("__").pop()} `;
  return `${name}${what.length > 60 ? `${what.slice(0, 57)}...` : what}`.trim();
}

export function tidyText(
  tool: string,
  input: Record<string, unknown>,
  raw: string,
  memory: ChatMemory | null,
  filters: readonly OutputFilter[] = []
): Tidied {
  const connector = tool.startsWith("mcp__");
  // Claude Code's own search tools print what grep and find print; a connector's JSON only loses its layout.
  const command =
    typeof input.command === "string" ? input.command : tool === "Grep" ? "grep -rn x ." : tool === "Glob" ? "find . -name x" : connector ? "aws x" : "";
  const ruled = command && (!connector || /^\s*[[{]/.test(raw)) ? compressOutput(command, raw, filters) : null;
  const first: Tidied =
    ruled?.changed && ruled.kind
      ? { text: ruled.text, kind: connector ? "connector" : ruled.kind, complete: ruled.complete, ruled: ruled.text, folded: false }
      : { text: raw, kind: null, complete: true, ruled: raw, folded: false };
  if (!memory || first.text.length < MIN_CHARS || NEVER_FOLDED.has(ruled?.kind ?? "")) return first;
  if (memory.askedAgain(callKey(tool, input))) return first;
  const text = foldRepeats(first.text, memory, "Make the same call again to get them.");
  if (!text || text.length > first.text.length * 0.9) return first;
  return { ...first, text, kind: first.kind ?? "repeat", folded: true };
}

export interface TidiedFile {
  content: string;
  startLine: number;
  numLines: number;
  note: string;
}

/** A file that Claude reads again, mostly unchanged: only the part that is new to the chat. */
export function tidyFile(filePath: string, content: string, startLine: number, memory: ChatMemory): TidiedFile | null {
  if (content.length < MIN_CHARS || memory.askedAgain(callKey("Read", { file_path: filePath }))) return null;
  const window = newWindow(content, memory);
  if (!window) return null;
  const lines = content.split("\n");
  const kept = lines.slice(window.from, window.to + 1);
  if (kept.join("\n").length > content.length * 0.7) return null;
  const at = (i: number) => startLine + i;
  const left = [
    ...(window.from > 0 ? [`${at(0)}-${at(window.from - 1)}`] : []),
    ...(window.to < lines.length - 1 ? [`${at(window.to + 1)}-${at(lines.length - 1)}`] : []),
  ].join(" and ");
  return {
    content: kept.join("\n"),
    startLine: at(window.from),
    numLines: kept.length,
    note: `ctx-compile: lines ${left} of ${filePath} are left out, because this chat already shows them unchanged. To see them again, read the file with offset ${at(0)}.`,
  };
}
