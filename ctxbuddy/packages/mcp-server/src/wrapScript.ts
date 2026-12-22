import { fileURLToPath } from "node:url";
import { splitScript, UnsupportedScript, type OutputFilter, type Segment } from "@ctx-compile/compiler/output";
import { isWrappable } from "./runCommand.js";

const RUNNER = `node "${fileURLToPath(new URL("./cli.js", import.meta.url)).replace(/\\/g, "/")}" run`;

/** Shorter tails are already small, and a pointer line would push real output out of them. */
const MIN_TAIL = 10;

const OPENS = /^(?:\{|for|while|until|if|select)(?:\s|$)/;
const CLOSES = /^(?:\}|done|fi)(?:\s|$)/;
const UNSAFE = /^(?:case|exec|eval|function|alias|trap|source|\.)(?:\s|$)/;

/**
 * Runs the plain test, build and lint commands of a Bash script through `ctx-compile run`.
 * Every other byte of the script stays as it was. A command is left alone when its output goes
 * to a file, to another program (except `tail`), to the background, or when it sits inside a
 * loop, condition or group. Returns null when nothing is changed.
 */
export function wrapScript(script: string, runner: string, own: readonly OutputFilter[] = []): string | null {
  let segments: Segment[];
  try {
    segments = splitScript(script);
  } catch (err) {
    if (err instanceof UnsupportedScript) return null;
    throw err;
  }
  const edits: Array<{ start: number; end: number; text: string }> = [];
  let depth = 0;
  for (const [n, seg] of segments.entries()) {
    const raw = script.slice(seg.start, seg.end);
    const text = raw.trim();
    const word = text.replace(/^(?:(?:do|then|else|!|time)\s+)+/, "");
    if (UNSAFE.test(word)) return null;
    if (OPENS.test(word)) depth++;
    else if (CLOSES.test(word) && --depth < 0) return null;
    if (depth > 0 || seg.before === "|" || seg.after === "&" || !isWrappable(text, own)) continue;

    let flags = "";
    if (seg.after === "|") {
      const next = segments[n + 1];
      const tail = /^tail\s+(?:-n\s*|-)(\d+)$/.exec(script.slice(next.start, next.end).trim());
      if (!tail || Number(tail[1]) < MIN_TAIL || next.after === "|" || next.after === "&") continue;
      flags = `--tail ${tail[1]} `;
    }
    const start = seg.start + raw.indexOf(text);
    const command = text.replace(/\s+2>&1$/, "");
    edits.push({ start, end: start + text.length, text: `${runner} ${flags}-- ${command}` });
  }
  if (depth !== 0 || edits.length === 0) return null;
  let result = script;
  for (const e of edits.reverse()) result = result.slice(0, e.start) + e.text + result.slice(e.end);
  return result;
}

/**
 * Test and build output is shortened by running the command through `ctx-compile run`, because
 * PostToolUse does not fire for a failing command, and failures print the most.
 */
export function wrapCommand(command: string, tool = "Bash", own: readonly OutputFilter[] = []): string | null {
  if (tool !== "PowerShell") return wrapScript(command, RUNNER, own);
  // PowerShell quotes and escapes differently, so only a command on its own is rewritten.
  const m = /^(cd (?:"[^"$`]+"|[\w./\\:-]+) && )?(.+)$/.exec(command.trim());
  if (!m || !isWrappable(m[2], own)) return null;
  return `${m[1] ?? ""}${RUNNER} -- ${m[2].replace(/\s+2>&1$/, "")}`;
}
