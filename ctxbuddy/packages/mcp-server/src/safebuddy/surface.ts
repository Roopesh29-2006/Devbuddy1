import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import type { ContextCompiler } from "@ctx-compile/compiler";
import { runCommand } from "./appSession.js";
import { matchesPage, type SafeConfig } from "./config.js";

export interface Page {
  /** `GET /api/orders/:id` */
  id: string;
  method: string;
  path: string;
  file?: string;
  line?: number;
  symbolId?: string;
  guards: string[];
  code: string;
}

export const SAFE_METHODS = new Set(["GET", "HEAD", "OPTIONS"]);

/** `{id}`, `<int:id>` and `:id(\\d+)` all become `:id`. */
export function plainPath(raw: string): string {
  const p = raw
    .replace(/<(?:\w+:)?(\w+)>/g, ":$1")
    .replace(/\{(\w+)(?::[^}]*)?\}/g, ":$1")
    .replace(/(:\w+)\([^)]*\)/g, "$1");
  return p.startsWith("/") ? p : `/${p}`;
}

export const paramsOf = (path: string): string[] => Array.from(path.matchAll(/:(\w+)/g), (m) => m[1]);

export interface Surface {
  pages: Page[];
  /** The folder that `file` starts from; the compiler reads the code there. */
  codeRoot: string;
  /** What was left out of the list, and why. */
  notes: string[];
}

const DJANGO_SCRIPT = path.join(path.dirname(fileURLToPath(import.meta.url)), "..", "..", "python-guard", "django_pages.py");

interface DjangoAnswer {
  pages: Array<{ path: string; methods: string[]; file: string; line: number; name: string; guards: string[]; code: string }>;
  outside: number;
  odd: string[];
}

/** Django builds its addresses with code, so Django is asked for them, in the same environment as the attacked app. */
async function djangoPages(python: string, dir: string, root: string, env: NodeJS.ProcessEnv): Promise<Surface> {
  let out = "";
  await runCommand(`${python} "${DJANGO_SCRIPT}" "${root}"`, dir, env, (t) => (out += t));
  const line = out.split(/\r?\n/).find((l) => l.startsWith("SAFEBUDDY"));
  if (!line) throw new Error(`Django did not give its list of pages:\n${out.trim().split(/\r?\n/).slice(-8).join("\n")}`);
  const found = JSON.parse(line.slice("SAFEBUDDY".length)) as DjangoAnswer;
  return {
    codeRoot: root,
    pages: found.pages.flatMap((p) => p.methods.map((method) => ({ id: `${method} ${p.path}`, method, path: p.path, file: p.file, line: p.line, symbolId: p.name, guards: p.guards, code: p.code }))),
    notes: [
      ...(found.outside ? [`${found.outside} pages come from installed packages (such as Django's own admin) and were not attacked.`] : []),
      ...(found.odd.length ? [`Not checked, because their address is a pattern SafeBuddy cannot fill in: ${found.odd.join(", ")}`] : []),
    ],
  };
}

/** `dir` is the app's folder in the copy, `root` the project's. */
export async function findPages(compiler: ContextCompiler, cfg: SafeConfig, dir: string, root: string, env: NodeJS.ProcessEnv): Promise<Surface> {
  const django = /^(.*?)\s*\bmanage\.py\b/.exec(cfg.app.command ?? "")?.[1];
  const all = django && fs.existsSync(path.join(dir, "manage.py")) ? await djangoPages(django, dir, root, env) : { pages: await codePages(compiler, dir), codeRoot: dir, notes: [] };
  return { ...all, pages: all.pages.filter((p) => wanted(cfg, p)) };
}

async function codePages(compiler: ContextCompiler, dir: string): Promise<Page[]> {
  const pages = await compiler.listGuardedPages(dir);
  return pages
    .filter((p) => p.method !== "ALL")
    .map((p) => {
      const path = plainPath(p.path);
      return { id: `${p.method} ${path}`, method: p.method, path, file: p.filePath, line: p.line, symbolId: p.symbolId, guards: p.guards, code: p.code };
    });
}

function wanted(cfg: SafeConfig, page: Page): boolean {
  const hits = (patterns: string[]) => patterns.some((p) => matchesPage(p, page.method, page.path));
  return (cfg.only.length === 0 || hits(cfg.only)) && !hits(cfg.skip);
}
