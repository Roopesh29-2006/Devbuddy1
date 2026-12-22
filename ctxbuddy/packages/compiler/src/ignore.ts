import fs from "node:fs";
import path from "node:path";

export const CTXIGNORE_FILENAME = ".ctxignore";

interface IgnoreRule {
  raw: string;
  dirOnly: boolean;
  /** `!pattern`: includes again what an earlier rule left out. */
  negated: boolean;
  dirRegex: RegExp;
  fileRegex: RegExp;
}

export interface CtxIgnoreMatcher {
  readonly patterns: string[];
  readonly mtimeMs: number | null;
  isIgnored: (relPath: string, isDirectory?: boolean) => boolean;
}

function escapeRegex(str: string): string {
  return str.replace(/[.+^${}()|[\]\\]/g, "\\$&");
}

function globToRegexSource(glob: string): string {
  let out = "";
  let i = 0;
  while (i < glob.length) {
    const ch = glob[i];
    if (ch === "*") {
      if (glob[i + 1] === "*") {
        if (glob[i + 2] === "/") {
          out += "(?:.*/)?";
          i += 3;
          continue;
        }
        out += ".*";
        i += 2;
        continue;
      }
      out += "[^/]*";
      i++;
      continue;
    }
    if (ch === "?") {
      out += "[^/]";
      i++;
      continue;
    }
    out += escapeRegex(ch);
    i++;
  }
  return out;
}

function compileRule(line: string): IgnoreRule | null {
  let cleaned = line.trim().replace(/\\/g, "/");
  if (!cleaned || cleaned.startsWith("#")) return null;

  const negated = cleaned.startsWith("!");
  if (negated) cleaned = cleaned.slice(1);
  const rooted = cleaned.startsWith("/");
  cleaned = cleaned.replace(/^\.\//, "").replace(/^\/+/, "");
  if (!cleaned) return null;

  const dirOnly = cleaned.endsWith("/");
  const body = dirOnly ? cleaned.replace(/\/+$/, "") : cleaned;
  if (!body) return null;

  const hasSlash = rooted || body.includes("/");
  const hasGlob = /[*?]/.test(body);
  const patternSrc = hasGlob ? globToRegexSource(body) : escapeRegex(body);
  const anchor = hasSlash ? "^" : "(?:^|/)";

  const dirRegex = new RegExp(`${anchor}${patternSrc}(?:/.*)?$`);
  const fileRegex = dirOnly
    ? new RegExp(`${anchor}${patternSrc}/.+$`)
    : new RegExp(`${anchor}${patternSrc}(?:/.*)?$`);

  return { raw: line.trim(), dirOnly, negated, dirRegex, fileRegex };
}

export function createCtxIgnoreMatcher(
  content: string,
  mtimeMs: number | null = null
): CtxIgnoreMatcher {
  const rules: IgnoreRule[] = [];
  for (const line of content.split(/\r?\n/)) {
    const rule = compileRule(line);
    if (rule) rules.push(rule);
  }

  return {
    patterns: rules.map((r) => r.raw),
    mtimeMs,
    isIgnored(relPath: string, isDirectory = false): boolean {
      if (rules.length === 0) return false;
      const normalized = relPath
        .replace(/\\/g, "/")
        .replace(/^\.\//, "")
        .replace(/^\/+/, "")
        .replace(/\/+$/, "");
      if (!normalized) return false;

      let ignored = false;
      for (const rule of rules) {
        if (isDirectory ? rule.dirRegex.test(normalized) : rule.fileRegex.test(normalized)) {
          ignored = !rule.negated;
        }
      }
      return ignored;
    },
  };
}

/**
 * Rules from the root `.gitignore`, then `.ctxignore`, so `!path` in `.ctxignore` can bring
 * back something git ignores.
 */
export function loadCtxIgnoreSync(repoRoot: string): CtxIgnoreMatcher {
  let content = "";
  let mtimeMs: number | null = null;
  for (const name of [".gitignore", CTXIGNORE_FILENAME]) {
    const file = path.join(path.resolve(repoRoot), name);
    try {
      // Added up, so a change to either file changes the total.
      mtimeMs = (mtimeMs ?? 0) + fs.statSync(file).mtimeMs;
      content += `${fs.readFileSync(file, "utf-8")}\n`;
    } catch {
      // this file does not exist
    }
  }
  return createCtxIgnoreMatcher(content, mtimeMs);
}

export async function loadCtxIgnore(repoRoot: string): Promise<CtxIgnoreMatcher> {
  return loadCtxIgnoreSync(repoRoot);
}
