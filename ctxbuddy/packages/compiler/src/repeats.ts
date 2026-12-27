/**
 * Finds text that a chat already shows. A model reads its whole chat again on every step, so a
 * file that was printed twice is paid for twice, each time. Only runs of lines that were shown in
 * the same order are left out; the first and the last line of a run stay, to say where it is.
 */

/** Shorter runs are not worth the note that replaces them. */
const MIN_LINES = 8;
const MIN_CHARS = 600;
/** "12<tab>code", "12:code" and "12-code", as cat -n, grep -n and the Read tool print them. */
const NUMBERED = /^\s*(\d{1,6})(?:\t|→|:|-)\s?/;

export const REPEAT_NOTE = /\[ctx-compile: \d+ lines? left out here; this chat already shows/;

/** Two 32-bit hashes (FNV-1a and a multiplicative one): a chance match would hide text. */
function hash(text: string): string {
  let a = 0x811c9dc5;
  let b = 0x9e3779b9;
  for (let i = 0; i < text.length; i++) {
    const c = text.charCodeAt(i);
    a = Math.imul(a ^ c, 0x01000193);
    b = Math.imul(b ^ c, 0x5bd1e995) + (b >>> 13);
  }
  return (a >>> 0).toString(36) + "." + (b >>> 0).toString(36);
}

/** One key for each line together with the line before it, so that the order counts too. */
export function lineKeys(text: string): string[] {
  const lines = text.split("\n");
  const keys: string[] = [];
  let before = NUMBERED.exec(lines[0]);
  for (let i = 1; i < lines.length; i++) {
    const now = NUMBERED.exec(lines[i]);
    // Line numbers that count up are not part of the text: after an edit the same code has others.
    const counted = before && now && Number(now[1]) === Number(before[1]) + 1;
    const a = counted ? lines[i - 1].slice(before![0].length) : lines[i - 1];
    const b = counted ? lines[i].slice(now![0].length) : lines[i];
    keys.push(hash(`${a.trimEnd()}\n${b.trimEnd()}`));
    before = now;
  }
  return keys;
}

/** The runs of lines, as [first, last], that are shown already and long enough to leave out. */
export function repeatedRuns(text: string, shown: { has(key: string): boolean }): Array<[number, number]> {
  const lines = text.split("\n");
  const keys = lineKeys(text);
  const runs: Array<[number, number]> = [];
  for (let i = 0; i < keys.length; i++) {
    if (!shown.has(keys[i])) continue;
    const first = i;
    while (i + 1 < keys.length && shown.has(keys[i + 1])) i++;
    const last = i + 1;
    if (last - first + 1 < MIN_LINES) continue;
    let chars = 0;
    for (let l = first; l <= last; l++) chars += lines[l].trim().length;
    if (chars >= MIN_CHARS) runs.push([first, last]);
  }
  return runs;
}

/** The text without what the chat already shows, or null when there is nothing to leave out. */
export function foldRepeats(
  text: string,
  shown: { has(key: string): boolean; where?(key: string): string | undefined },
  again: string
): string | null {
  const runs = repeatedRuns(text, shown);
  if (runs.length === 0) return null;
  const lines = text.split("\n");
  const keys = shown.where ? lineKeys(text) : [];
  const out: string[] = [];
  let at = 0;
  for (const [first, last] of runs) {
    out.push(...lines.slice(at, first + 1));
    const left = last - first - 1;
    const where = shown.where?.(keys[first]);
    out.push(`[ctx-compile: ${left} lines left out here; this chat already shows them, unchanged${where ? `, in the result of: ${where}` : ""}. ${again}]`);
    at = last;
  }
  out.push(...lines.slice(at));
  return out.join("\n");
}

/** The part of a file that is new to the chat, with a few lines around it; both ends count from 0. */
export function newWindow(text: string, shown: { has(key: string): boolean }, around = 3): { from: number; to: number } | null {
  const runs = repeatedRuns(text, shown);
  if (runs.length === 0) return null;
  const count = text.split("\n").length;
  const start = runs[0][0] === 0 ? runs[0][1] + 1 : 0;
  const end = runs[runs.length - 1][1] === count - 1 ? runs[runs.length - 1][0] - 1 : count - 1;
  if (start === 0 && end === count - 1) return null;
  // All of it was shown: the first lines are enough to say which file this is.
  if (start > end) return { from: 0, to: Math.min(count - 1, around - 1) };
  return { from: Math.max(0, start - around), to: Math.min(count - 1, end + around) };
}
