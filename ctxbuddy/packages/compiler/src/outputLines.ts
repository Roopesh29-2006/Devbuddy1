/** Small steps on the lines of a command's output, shared by the rules that shorten it. */

const EDGE_LINES = 60;
const MAX_KEPT_ERRORS = 80;

export const ERROR_RE =
  /\b(?:\w*error|\w*exception|errors|fail|failed|failure|failures|panic|fatal|expected|actual|received|assert\w*|cannot|undefined|traceback)\b|✖|✗|✕|×|^not ok/i;

/** Lines without colour codes and progress-bar redraws. */
export function plainLines(raw: string): string[] {
  return raw
    // eslint-disable-next-line no-control-regex
    .replace(/\u001b\[[0-9;?]*[ -/]*[@-~]/g, "")
    .replace(/\r+\n/g, "\n")
    .split("\n")
    .map((line) => line.slice(line.lastIndexOf("\r") + 1));
}

export function collapseBlank(lines: string[]): string[] {
  return lines.filter((line, i) => line !== "" || (i > 0 && lines[i - 1] !== ""));
}

/** The same without spaces at the end of a line and without runs of blank lines. */
export const cleanLines = (raw: string): string[] =>
  collapseBlank(plainLines(raw).map((line) => line.trimEnd()));

/** Keeps the start, the end and every error line of a long text. */
export function capLines(lines: string[], head = EDGE_LINES, tail = EDGE_LINES, slack = 20): string[] {
  if (lines.length <= head + tail + slack) return lines;
  const out = lines.slice(0, head);
  const tailStart = lines.length - tail;
  let keptErrors = 0;
  let gap = 0;
  const closeGap = () => {
    if (gap > 0) out.push(`(${gap} line${gap === 1 ? "" : "s"} left out)`);
    gap = 0;
  };
  for (const line of lines.slice(head, tailStart)) {
    if (keptErrors < MAX_KEPT_ERRORS && ERROR_RE.test(line)) {
      closeGap();
      keptErrors++;
      out.push(line);
    } else gap++;
  }
  closeGap();
  return [...out, ...lines.slice(tailStart)];
}

export function collapseRepeats(lines: string[]): string[] {
  const out: string[] = [];
  for (let i = 0; i < lines.length; ) {
    let n = 1;
    while (i + n < lines.length && lines[i + n] === lines[i]) n++;
    out.push(n > 2 ? `${lines[i]} (x${n})` : lines[i]);
    if (n === 2) out.push(lines[i]);
    i += n;
  }
  return out;
}

/** Rewrites every run of at least `min` neighbouring lines that match. */
export function onRuns(
  lines: string[],
  re: RegExp,
  rewrite: (rows: RegExpExecArray[]) => string[],
  min = 2
): string[] {
  const out: string[] = [];
  for (let i = 0; i < lines.length; ) {
    const rows: RegExpExecArray[] = [];
    for (let m = re.exec(lines[i]); m; m = i + rows.length < lines.length ? re.exec(lines[i + rows.length]) : null) rows.push(m);
    out.push(...(rows.length >= min ? rewrite(rows) : lines.slice(i, i + Math.max(1, rows.length))));
    i += Math.max(1, rows.length);
  }
  return out;
}

/**
 * `folder/: a b c` for each folder with several names. With `keepOrder`, only neighbours are put
 * together, because the order of the rows may mean something.
 */
export function foldPaths(paths: string[], { separator = " ", keepOrder = false } = {}): string[] {
  const groups: Array<{ dir: string; names: string[] }> = [];
  const open = new Map<string, string[]>();
  for (const p of paths) {
    const dir = p.slice(0, p.lastIndexOf("/", p.length - 2) + 1);
    let names = open.get(dir);
    if (!names) {
      if (keepOrder) open.clear();
      names = [];
      open.set(dir, names);
      groups.push({ dir, names });
    }
    names.push(p.slice(dir.length));
  }
  return groups.map(({ dir, names }) =>
    dir && names.length > 1 ? `${dir}: ${names.join(separator)}` : dir + names.join(separator)
  );
}
