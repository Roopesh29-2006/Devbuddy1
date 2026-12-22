/** Splits a Bash script into its commands, without looking inside quotes, here-documents or brackets. */
export interface Segment {
  start: number;
  end: number;
  /** Operator before and after the command: "", "\n", ";", "&&", "||", "|" or "&". */
  before: string;
  after: string;
}

/** Thrown when the script uses syntax this scanner does not follow. */
export class UnsupportedScript extends Error {}

/** Index just after the quote, substitution or bracket that opens at `i`. */
function skipNested(s: string, i: number): number {
  if (s[i] === "'") {
    const end = s.indexOf("'", i + 1);
    if (end < 0) throw new UnsupportedScript();
    return end + 1;
  }
  if (s[i] === '"') {
    for (let j = i + 1; j < s.length; ) {
      if (s[j] === '"') return j + 1;
      if (s[j] === "`") throw new UnsupportedScript();
      if (s[j] === "\\") j += 2;
      else if (s[j] === "$" && s[j + 1] === "(") j = skipNested(s, j + 1);
      else j++;
    }
    throw new UnsupportedScript();
  }
  // "("
  if (s[i + 1] === "(" || s[i + 1] === ")") throw new UnsupportedScript(); // arithmetic, function
  for (let j = i + 1; j < s.length; ) {
    if (s[j] === ")") return j + 1;
    if (s[j] === "`" || s.startsWith("<<", j)) throw new UnsupportedScript();
    if (s[j] === "\\") j += 2;
    else if (s[j] === "'" || s[j] === '"' || s[j] === "(") j = skipNested(s, j);
    else j++;
  }
  throw new UnsupportedScript();
}

export function splitScript(s: string): Segment[] {
  const out: Segment[] = [];
  const heredocs: Array<{ word: string; dash: boolean }> = [];
  let start = 0;
  let before = "";
  let i = 0;
  const cut = (op: string, length: number) => {
    out.push({ start, end: i, before, after: op });
    i += length;
    start = i;
    before = op;
  };
  while (i < s.length) {
    const c = s[i];
    if (c === "\\") i += 2;
    else if (c === "'" || c === '"' || c === "(") i = skipNested(s, i);
    else if (c === "`" || c === ")") throw new UnsupportedScript();
    else if (c === "#" && (i === 0 || /[\s;&|]/.test(s[i - 1]))) {
      while (i < s.length && s[i] !== "\n") i++;
    } else if (s.startsWith("<<<", i)) i += 3;
    else if (s.startsWith("<<", i)) {
      const m = /^<<(-?)[ \t]*(?:'([\w.-]+)'|"([\w.-]+)"|\\?([\w.-]+))/.exec(s.slice(i, i + 200));
      if (!m) throw new UnsupportedScript();
      heredocs.push({ word: m[2] ?? m[3] ?? m[4], dash: m[1] === "-" });
      i += m[0].length;
    } else if (c === "\n") {
      cut("\n", 1);
      for (const { word, dash } of heredocs.splice(0)) {
        for (;;) {
          if (i >= s.length) throw new UnsupportedScript();
          const eol = s.indexOf("\n", i);
          const line = s.slice(i, eol < 0 ? s.length : eol).replace(/\r$/, "");
          i = eol < 0 ? s.length : eol + 1;
          if ((dash ? line.replace(/^\t+/, "") : line) === word) break;
        }
      }
      start = i;
    } else if (c === ";") {
      if (s[i + 1] === ";") throw new UnsupportedScript();
      cut(";", 1);
    } else if (s.startsWith("&&", i) || s.startsWith("||", i)) cut(s.slice(i, i + 2), 2);
    else if (c === "|") cut("|", s[i + 1] === "&" ? 2 : 1);
    else if (c === "&" && !/[<>]/.test(s[i - 1] ?? "") && s[i + 1] !== ">") cut("&", 1);
    else i++;
  }
  if (heredocs.length) throw new UnsupportedScript();
  out.push({ start, end: s.length, before, after: "" });
  return out;
}

/** Commands that print nothing worth a rule of its own. */
const SILENT = /^(?:cd|mkdir|rm|mv|cp|touch|chmod|export|set|unset|sleep|true|:|echo|printf)(?:\s|$)/;
const CONTROL = /^(?:if|then|else|elif|fi|for|while|until|do|done|case|esac|select|function|exec|eval|source|trap|\.|[{}!])(?:\s|$)/;
/** Shows a part of what comes in, and nothing else. */
const PAGER = /^(?:cat|(?:head|tail)(?:\s+-(?:n\s*)?\d+)?)$/;
const QUOTED = /"(?:[^"\\]|\\[^])*"|'[^']*'/g;

export interface PrintedCommand {
  /** Without environment settings and without what redirects errors. */
  text: string;
  /** True when `head` or `tail` shows only a part of its output. */
  cut: boolean;
}

export interface PrintedScript {
  commands: PrintedCommand[];
  /** True when everything on the screen comes from these commands. */
  whole: boolean;
}

const withoutPrefix = (text: string) =>
  text.replace(/^(?:[A-Za-z_]\w*=(?:"[^"]*"|'[^']*'|\S*)\s+)+/, "").replace(/\s+2>\s*(?:&1|\/dev\/null)/g, "");

/** The commands of a script that print something. */
export function printedCommands(script: string): PrintedScript {
  let segments: Segment[];
  try {
    segments = splitScript(script);
  } catch (err) {
    if (!(err instanceof UnsupportedScript)) throw err;
    const parts = script.split(/&&|\|\|?|;|\n/).map((p) => withoutPrefix(p.trim()));
    return { commands: parts.filter((p) => p && !SILENT.test(p)).map((text) => ({ text, cut: false })), whole: false };
  }
  const commands: PrintedCommand[] = [];
  let whole = true;
  for (const [i, seg] of segments.entries()) {
    const text = withoutPrefix(script.slice(seg.start, seg.end).trim());
    if (!text || text.startsWith("#")) continue;
    if (seg.before === "|" && PAGER.test(text)) {
      const source = commands.at(-1);
      if (source && !text.startsWith("cat")) source.cut = true;
      continue;
    }
    const next = segments[i + 1];
    const paged = seg.after === "|" && PAGER.test(script.slice(next.start, next.end).trim());
    // Another program, a file or a condition decides what is printed.
    if (seg.before === "|" || (seg.after === "|" && !paged) || seg.after === "&" || CONTROL.test(text) || /[>(]/.test(text.replace(QUOTED, ""))) {
      whole = false;
    }
    if (!SILENT.test(text)) commands.push({ text, cut: false });
  }
  return { commands, whole };
}
