import fs from "node:fs/promises";
import path from "node:path";
import { mineGitCoChanges, readPastCommits, type CoChangePair, type PastCommit } from "./gitGraph.js";
import { CodeGraph } from "./graph.js";
import { loadCtxIgnore, type CtxIgnoreMatcher } from "./ignore.js";
import { packContext } from "./packer.js";
import { rankSymbols } from "./rank.js";
import { applyEdits, type RenameResult } from "./rename.js";
import { guardsOf, type FileGuards } from "./guards.js";
import { listPages, type LoopedCall, type PageInfo } from "./pages.js";
import { detectLanguage } from "./languages.js";
import { AstParser, type ParsedFileResult } from "./parser.js";
import type {
  CompileRequest,
  CompileResult,
  GraphSnapshot,
  SymbolNode,
} from "./types.js";

export const IGNORE_DIRS = new Set([
  "node_modules",
  ".git",
  "dist",
  "build",
  ".next",
  "coverage",
  ".venv",
  "venv",
  "__pycache__",
  ".turbo",
  ".cache",
  ".ctx-compile",
  ".gradle",
  ".build",
  "DerivedData",
  "Pods",
]);

/** Downloaded packages that Go and PHP projects keep in their repository. A shop's own "vendor" folder is code. */
const VENDORED = ["modules.txt", "autoload.php"];

/** True when a request path such as /orders/7 is answered by a declared one such as /orders/:id. */
function samePage(declared: string, asked: string): boolean {
  const parts = declared.split("/");
  const given = asked.split("?")[0].split("/");
  return (
    parts.length === given.length &&
    parts.every((p, i) => p === given[i] || (given[i] !== "" && /^(?::|\{|<)/.test(p)))
  );
}

const GIT_COCHANGE_TTL_MS = 30_000;

const DISK_CACHE_DIR = ".ctx-compile";
/** Raise this when the parser's output changes, so old caches are dropped. */
const DISK_CACHE_VERSION = 4;

export interface IncrementalIndexStats {
  parsedFiles: number;
  cachedFiles: number;
  removedFiles: number;
  durationMs: number;
}

interface CachedParsedFile {
  mtimeMs: number;
  size: number;
  parsed: ParsedFileResult;
}

interface CollectedFile {
  absPath: string;
  relPath: string;
  mtimeMs: number;
  size: number;
}

export interface ContextCompilerOptions {
  /**
   * Keep parsed files in `<repo>/.ctx-compile/index.json` so a new process does not have to
   * parse everything again. The folder ignores itself in git.
   */
  diskCache?: boolean;
}

export class ContextCompiler {
  constructor(private readonly options: ContextCompilerOptions = {}) {}

  private readonly parser = new AstParser();
  private graph = new CodeGraph();
  private indexedRoot: string | null = null;
  private fileMtimes = new Map<string, number>();
  private parsedFileCache = new Map<string, CachedParsedFile>();
  private ctxIgnoreMtimeMs: number | null = null;
  private gitCoChangesCache: {
    repoRoot: string;
    pairs: CoChangePair[];
    commits: PastCommit[];
    fetchedAt: number;
  } | null = null;

  public lastIncrementalStats: IncrementalIndexStats = {
    parsedFiles: 0,
    cachedFiles: 0,
    removedFiles: 0,
    durationMs: 0,
  };

  async indexRepo(repoRoot: string, force = false): Promise<void> {
    const start = performance.now();
    const absRoot = path.resolve(repoRoot);
    const ignoreMatcher = await loadCtxIgnore(absRoot);
    const files = await collectSourceFiles(absRoot, ignoreMatcher);

    if (
      !force &&
      this.indexedRoot === absRoot &&
      this.ctxIgnoreMtimeMs === ignoreMatcher.mtimeMs &&
      this.isCacheFresh(absRoot, files)
    ) {
      this.lastIncrementalStats = {
        parsedFiles: 0,
        cachedFiles: files.length,
        removedFiles: 0,
        durationMs: Math.round(performance.now() - start),
      };
      return;
    }

    const sameRoot = !force && this.indexedRoot === absRoot;
    const useDisk = Boolean(this.options.diskCache);
    const prevCache = sameRoot
      ? this.parsedFileCache
      : useDisk && !force
        ? await readDiskCache(absRoot)
        : new Map<string, CachedParsedFile>();

    const nextGraph = new CodeGraph();
    const nextMtimes = new Map<string, number>();
    const nextCache = new Map<string, CachedParsedFile>();

    let parsedFiles = 0;
    let cachedFiles = 0;

    for (const file of files) {
      const lang = detectLanguage(file.absPath);
      if (!lang) continue;

      const prev = prevCache.get(file.relPath);
      let parsed: ParsedFileResult;

      if (prev && prev.mtimeMs === file.mtimeMs && prev.size === file.size) {
        parsed = prev.parsed;
        cachedFiles++;
      } else {
        const source = await fs.readFile(file.absPath, "utf-8");
        parsed = await this.parser.parseFile(file.relPath, source, lang);
        parsedFiles++;
      }
      // The graph adds route prefixes to its symbols, so the cache keeps its own copies.
      const cachedParse = useDisk
        ? { ...parsed, symbols: parsed.symbols.map((s) => ({ ...s })) }
        : parsed;

      nextGraph.addFile(
        {
          filePath: file.relPath,
          language: parsed.language,
          mtimeMs: file.mtimeMs,
          rawTokens: parsed.rawTokens,
          imports: parsed.imports,
          importBindings: parsed.importBindings,
          routerMounts: parsed.routerMounts,
          symbolIds: parsed.symbols.map((s) => s.id),
        },
        parsed.symbols
      );
      nextMtimes.set(file.relPath, file.mtimeMs);
      nextCache.set(file.relPath, {
        mtimeMs: file.mtimeMs,
        size: file.size,
        parsed: cachedParse,
      });
    }
    if (useDisk && parsedFiles > 0) await writeDiskCache(absRoot, nextCache);

    let removedFiles = 0;
    if (sameRoot) {
      for (const relPath of prevCache.keys()) {
        if (!nextCache.has(relPath)) {
          removedFiles++;
        }
      }
    }

    let coChanges: CoChangePair[];
    const now = Date.now();
    if (
      !force &&
      this.gitCoChangesCache &&
      this.gitCoChangesCache.repoRoot === absRoot &&
      now - this.gitCoChangesCache.fetchedAt < GIT_COCHANGE_TTL_MS
    ) {
      coChanges = this.gitCoChangesCache.pairs;
    } else {
      const commits = readPastCommits(absRoot);
      coChanges = await mineGitCoChanges(absRoot);
      this.gitCoChangesCache = {
        repoRoot: absRoot,
        pairs: coChanges,
        commits: await commits,
        fetchedAt: now,
      };
    }

    nextGraph.buildEdges(coChanges);

    this.graph = nextGraph;
    this.indexedRoot = absRoot;
    this.fileMtimes = nextMtimes;
    this.parsedFileCache = nextCache;
    this.ctxIgnoreMtimeMs = ignoreMatcher.mtimeMs;
    this.lastIncrementalStats = {
      parsedFiles,
      cachedFiles,
      removedFiles,
      durationMs: Math.round(performance.now() - start),
    };
  }

  private isCacheFresh(_absRoot: string, files: CollectedFile[]): boolean {
    if (files.length !== this.parsedFileCache.size) return false;
    for (const f of files) {
      const cached = this.parsedFileCache.get(f.relPath);
      if (!cached || cached.mtimeMs !== f.mtimeMs || cached.size !== f.size) {
        return false;
      }
    }
    return true;
  }

  async compile(
    repoRoot: string,
    request: CompileRequest
  ): Promise<CompileResult> {
    const start = performance.now();
    await this.indexRepo(repoRoot);

    const tokenBudget = request.tokenBudget ?? 4000;
    const ranking = rankSymbols(this.graph, request.task, this.gitCoChangesCache?.commits);
    const compileTimeMs = Math.round(performance.now() - start);

    return packContext(this.graph, {
      task: request.task,
      tokenBudget,
      ranking,
      compileTimeMs,
      minRelevanceScore: request.minRelevanceScore,
      maxSymbols: request.maxSymbols,
      maxPerFile: request.maxPerFile,
      focusFiles: request.focusFiles,
      focusSymbols: request.focusSymbols,
      excludeSymbols: request.excludeSymbols,
    });
  }

  async expandSymbol(
    repoRoot: string,
    symbolIdOrName: string
  ): Promise<SymbolNode | null> {
    await this.indexRepo(repoRoot);

    const direct = this.graph.nodes.get(symbolIdOrName);
    if (direct) return direct;

    for (const sym of this.graph.nodes.values()) {
      if (
        sym.qualifiedName === symbolIdOrName ||
        sym.name === symbolIdOrName
      ) {
        return sym;
      }
    }
    return null;
  }

  /** All symbols whose id, qualified name or name equals `query`, optionally in one file. */
  async findSymbols(
    repoRoot: string,
    query: string,
    filePath?: string
  ): Promise<SymbolNode[]> {
    await this.indexRepo(repoRoot);
    const direct = this.graph.nodes.get(query);
    if (direct) return [direct];
    const file = filePath?.replace(/\\/g, "/");
    const inFile = Array.from(this.graph.nodes.values()).filter(
      (s) => !file || s.filePath === file || s.filePath.endsWith(`/${file}`)
    );
    const qualified = inFile.filter((s) => s.qualifiedName === query);
    return qualified.length > 0 ? qualified : inFile.filter((s) => s.name === query);
  }

  /** Symbols whose name contains `query` (any case), best match first. */
  async searchSymbols(repoRoot: string, query: string, limit = 20): Promise<SymbolNode[]> {
    await this.indexRepo(repoRoot);
    const q = query.toLowerCase();
    const rank = (s: SymbolNode) => {
      const name = s.name.toLowerCase();
      return name === q ? 0 : name.startsWith(q) ? 1 : name.includes(q) ? 2 : 3;
    };
    return Array.from(this.graph.nodes.values())
      .filter((s) => s.qualifiedName.toLowerCase().includes(q))
      .sort((a, b) => rank(a) - rank(b) || a.name.length - b.name.length || a.id.localeCompare(b.id))
      .slice(0, limit);
  }

  /** Symbols of one file in source order, or null when the file is not indexed. */
  async outlineFile(
    repoRoot: string,
    filePath: string
  ): Promise<{ filePath: string; rawTokens: number; symbols: SymbolNode[] } | null> {
    await this.indexRepo(repoRoot);
    const wanted = path.isAbsolute(filePath)
      ? path.relative(path.resolve(repoRoot), filePath).replace(/\\/g, "/")
      : filePath.replace(/\\/g, "/").replace(/^\.\//, "");
    const info =
      this.graph.files.get(wanted) ??
      Array.from(this.graph.files.values()).find((f) => f.filePath.endsWith(`/${wanted}`));
    if (!info) return null;
    const symbols = info.symbolIds
      .map((id) => this.graph.nodes.get(id))
      .filter((s): s is SymbolNode => Boolean(s))
      .sort((a, b) => a.startLine - b.startLine || b.endLine - a.endLine);
    return { filePath: info.filePath, rawTokens: info.rawTokens, symbols };
  }

  /** HTTP pages declared in the repo. */
  async listPages(repoRoot: string): Promise<PageInfo[]> {
    await this.indexRepo(repoRoot);
    return listPages(this.graph.nodes.values());
  }

  /** The pages, each with its code and the names of the checks in front of it (`requireLogin`, `Depends(...)`). */
  async listGuardedPages(repoRoot: string): Promise<Array<PageInfo & { guards: string[]; code: string }>> {
    const pages = await this.listPages(repoRoot);
    const withPages = new Set(pages.map((p) => p.filePath));
    const files = new Map<string, FileGuards>();
    for (const file of this.fileMtimes.keys()) {
      const language = detectLanguage(file);
      if (!language) continue;
      const source = await fs.readFile(path.join(path.resolve(repoRoot), file), "utf-8").catch(() => "");
      if (withPages.has(file) || /\.use\(/.test(source)) files.set(file, await this.parser.guards(source, language));
    }
    return pages.map((p) => ({ ...p, guards: guardsOf(p, files), code: this.graph.nodes.get(p.symbolId)?.body ?? "" }));
  }

  /**
   * Calls that wait for something inside a loop, in the page's handler or in code it calls
   * (two calls deep). Read from the source, so it says what looks repeated, not what was slow.
   */
  async findLoopedCalls(
    repoRoot: string,
    method: string,
    pagePath: string
  ): Promise<Array<LoopedCall & { filePath: string }>> {
    const page = (await this.listPages(repoRoot)).find(
      (p) => p.method === method.toUpperCase() && samePage(p.path, pagePath)
    );
    const start = page && this.graph.nodes.get(page.symbolId);
    if (!start) return [];
    const reached = new Map<string, SymbolNode>([[start.id, start]]);
    let frontier = [start];
    for (let depth = 0; depth < 2; depth++) {
      frontier = frontier.flatMap((s) =>
        (this.graph.outgoing.get(s.id) ?? []).flatMap((e) => {
          const to = this.graph.nodes.get(e.to);
          if (!to || e.kind !== "calls" || reached.has(to.id)) return [];
          reached.set(to.id, to);
          return [to];
        })
      );
    }
    const out: Array<LoopedCall & { filePath: string }> = [];
    const byFile = new Map<string, SymbolNode[]>();
    for (const s of reached.values()) byFile.set(s.filePath, [...(byFile.get(s.filePath) ?? []), s]);
    for (const [filePath, symbols] of byFile) {
      const source = await fs.readFile(path.join(path.resolve(repoRoot), filePath), "utf-8");
      for (const call of await this.parser.loopedCalls(source, symbols[0].language)) {
        if (symbols.some((s) => call.line >= s.startLine && call.line <= s.endLine)) out.push({ ...call, filePath });
      }
    }
    return out;
  }

  /** Symbols that use `symbol`, each with the first line where it does. */
  async findReferences(
    repoRoot: string,
    symbol: SymbolNode
  ): Promise<Array<{ from: SymbolNode; line: number; text: string }>> {
    await this.indexRepo(repoRoot);
    const seen = new Set<string>();
    const refs: Array<{ from: SymbolNode; line: number; text: string }> = [];
    for (const edge of this.graph.incoming.get(symbol.id) ?? []) {
      const from = this.graph.nodes.get(edge.from);
      if (!from || edge.kind === "git_cochange" || seen.has(from.id)) continue;
      seen.add(from.id);
      const word = new RegExp(`(?<![\\w$])${escapeRegExp(symbol.name)}(?![\\w$])`);
      const lines = from.body.split(/\r?\n/);
      const docLines = from.docComment ? from.docComment.split(/\r?\n/).length : 0;
      const at = lines.findIndex((l, i) => i >= docLines && word.test(l));
      refs.push({
        from,
        line: at < 0 ? from.startLine : Math.max(from.startLine, from.startLine + at - docLines),
        text: at < 0 ? edge.kind : lines[at].trim().slice(0, 140),
      });
    }
    // A class is reported through the method that does the call, not a second time as a whole.
    return refs.filter(
      (r) =>
        r.from.kind !== "class" ||
        !refs.some(
          (o) =>
            o !== r &&
            o.from.filePath === r.from.filePath &&
            o.from.startLine >= r.from.startLine &&
            o.from.endLine <= r.from.endLine
        )
    );
  }

  /**
   * Replaces one symbol's source, or inserts code before/after it, without the caller
   * quoting the old code. Refuses when the file would no longer parse.
   */
  async editSymbol(
    repoRoot: string,
    symbol: SymbolNode,
    code: string,
    position: "replace" | "before" | "after" = "replace"
  ): Promise<{ ok: true; startLine: number; endLine: number } | { ok: false; error: string }> {
    const absPath = path.join(path.resolve(repoRoot), symbol.filePath);
    const source = await fs.readFile(absPath, "utf-8");
    const node = symbol.docComment
      ? symbol.body.slice(symbol.docComment.length + 1)
      : symbol.body;

    let lineStart = 0;
    for (let l = 1; l < symbol.startLine; l++) lineStart = source.indexOf("\n", lineStart) + 1;
    const start = source.indexOf(node, lineStart);
    const lineEnd = source.indexOf("\n", lineStart);
    if (start < 0 || (lineEnd >= 0 && start > lineEnd)) {
      return { ok: false, error: `${symbol.filePath} changed since it was indexed; try again` };
    }

    const eol = source.includes("\r\n") ? "\r\n" : "\n";
    let insert = code.replace(/\r?\n/g, eol).replace(/\s+$/, "");
    const indent = /^[ \t]*/.exec(source.slice(lineStart))?.[0] ?? "";
    let next: string;
    let firstLine = symbol.startLine;
    if (position === "replace") {
      // `export` sits outside the symbol, so do not write it twice.
      const before = source.slice(lineStart, start).trim();
      insert = insert.trimStart();
      if (before && insert.startsWith(`${before} `)) insert = insert.slice(before.length + 1);
      next = source.slice(0, start) + insert + source.slice(start + node.length);
    } else if (position === "before") {
      const docLines = symbol.docComment ? symbol.docComment.split(/\r?\n/).length : 0;
      let at = lineStart;
      for (let i = 0; i < docLines; i++) at = source.lastIndexOf("\n", at - 2) + 1;
      firstLine -= docLines;
      next = `${source.slice(0, at)}${indentFirst(insert, indent)}${eol}${eol}${source.slice(at)}`;
    } else {
      const nl = source.indexOf("\n", start + node.length);
      const at = nl < 0 ? source.length : nl + 1;
      const lead = nl < 0 ? eol + eol : eol;
      firstLine = symbol.endLine + 2;
      next = `${source.slice(0, at)}${lead}${indentFirst(insert, indent)}${eol}${source.slice(at)}`;
    }

    if (
      (await this.parser.hasSyntaxError(next, symbol.language)) &&
      !(await this.parser.hasSyntaxError(source, symbol.language))
    ) {
      return { ok: false, error: `${symbol.filePath} would no longer parse; nothing was written` };
    }
    await fs.writeFile(absPath, next, "utf-8");
    return {
      ok: true,
      startLine: firstLine,
      endLine: firstLine + insert.split("\n").length - 1,
    };
  }

  /**
   * Removes one symbol with the comment above it. Refuses while other code still names it,
   * and when the file would no longer parse.
   */
  async deleteSymbol(repoRoot: string, symbol: SymbolNode): Promise<{ ok: true } | { ok: false; error: string }> {
    const no = (error: string) => ({ ok: false as const, error: `${error}; nothing was deleted` });
    const root = path.resolve(repoRoot);
    const uses = new Set((await this.findReferences(repoRoot, symbol)).map((r) => `${r.from.filePath}:${r.line}`));
    if (symbol.kind !== "method") {
      // A mention that is not a call, such as an import or an export list, breaks as well.
      const word = new RegExp(`(?<![\\w$])${escapeRegExp(symbol.name)}(?![\\w$])`);
      const followsImports = /^(?:typescript|tsx|javascript|python)$/.test(symbol.language);
      const reach = followsImports ? this.graph.filesReaching(symbol.filePath) : new Set(this.graph.files.keys());
      const twins = new Set(Array.from(this.graph.nodes.values()).filter((s) => s.name === symbol.name && s.id !== symbol.id).map((s) => s.filePath));
      for (const file of reach) {
        if (twins.has(file) && file !== symbol.filePath) continue; // it has its own
        (await fs.readFile(path.join(root, file), "utf-8")).split("\n").forEach((text, i) => {
          const own = file === symbol.filePath && i + 1 >= symbol.startLine && i + 1 <= symbol.endLine;
          if (!own && word.test(text) && !/^\s*(?:\/\/|#|\*|\/\*)/.test(text)) uses.add(`${file}:${i + 1}`);
        });
      }
    }
    if (uses.size > 0) {
      const list = Array.from(uses);
      return no(`${symbol.qualifiedName} is still used in ${list.slice(0, 8).join(", ")}${list.length > 8 ? ` and ${list.length - 8} more` : ""}`);
    }

    const file = path.join(root, symbol.filePath);
    const source = await fs.readFile(file, "utf-8");
    const lines = source.split("\n");
    const node = (symbol.docComment ? symbol.body.slice(symbol.docComment.length + 1) : symbol.body).split("\n");
    const first = lines[symbol.startLine - 1] ?? "";
    const last = lines[symbol.endLine - 1] ?? "";
    const before = first.slice(0, first.indexOf(node[0].trimEnd()));
    const after = last.slice(last.lastIndexOf(node[node.length - 1].trimEnd()) + node[node.length - 1].trimEnd().length);
    if (!first.includes(node[0].trimEnd()) || !/^\s*(?:export\s+(?:default\s+)?)?$/.test(before) || !/^[;,\s]*$/.test(after)) {
      return no(`${symbol.qualifiedName} shares its lines with other code`);
    }
    let from = symbol.startLine - 1 - (symbol.docComment ? symbol.docComment.split("\n").length : 0);
    if (/^\s*@|^\s*\}?\)\s*$/.test(lines[from - 1] ?? "")) return no(`line ${from} above ${symbol.qualifiedName} may belong to it`);
    let to = symbol.endLine;
    if (!lines[to]?.trim() && !lines[from - 1]?.trim()) to++; // one blank line is enough
    if (to > lines.length) from = Math.max(0, from - 1);
    const next = [...lines.slice(0, from), ...lines.slice(to)].join("\n");
    if ((await this.parser.hasSyntaxError(next, symbol.language)) && !(await this.parser.hasSyntaxError(source, symbol.language))) {
      return no(`${symbol.filePath} would no longer parse`);
    }
    await fs.writeFile(file, next, "utf-8");
    return { ok: true };
  }

  /**
   * Renames a top-level function, class, type or constant in every file that can see it.
   * Writes all files or none.
   */
  async renameSymbol(
    repoRoot: string,
    symbol: SymbolNode,
    newName: string
  ): Promise<({ ok: true } & RenameResult) | { ok: false; error: string }> {
    const no = (error: string) => ({ ok: false as const, error: `${error}; nothing was written` });
    const { name, language } = symbol;
    if (!/^(?:typescript|tsx|javascript|python)$/.test(language)) return no(`renaming is not supported for ${language} yet`);
    if (symbol.kind === "method" || symbol.qualifiedName.includes(".") || /[ /]/.test(name)) {
      return no(`${symbol.qualifiedName} is not a top-level function, class, type or constant, so its users cannot be told apart by name`);
    }
    if (!/^[A-Za-z_$][\w$]*$/.test(newName) || newName === name) return no(`"${newName}" is not a new valid name`);
    await this.indexRepo(repoRoot);
    const twins = Array.from(this.graph.nodes.values()).filter((s) => s.name === name && s.id !== symbol.id);
    const root = path.resolve(repoRoot);
    const reach = this.graph.filesReaching(symbol.filePath);
    const twin = twins.find((s) => reach.has(s.filePath));
    if (twin) return no(`${twin.filePath}:${twin.startLine} also defines "${name}"`);

    const writes: Array<{ file: string; before: string; after: string }> = [];
    const changed: RenameResult["changed"] = [];
    const notChanged: string[] = [];
    for (const [filePath, info] of this.graph.files) {
      const file = path.join(root, filePath);
      const source = await fs.readFile(file, "utf-8");
      if (!source.includes(name)) continue;
      const mentions = () =>
        source.split("\n").flatMap((l, i) => (new RegExp(`(?<![\\w$])${escapeRegExp(name)}(?![\\w$])`).test(l) ? [i + 1] : []));
      if (!reach.has(filePath)) {
        const from = this.graph.unresolvedImport(filePath, source, name);
        const stem = path.posix.basename(symbol.filePath).replace(/\.\w+$/, "");
        const folder = path.posix.basename(path.posix.dirname(symbol.filePath));
        if (from && from.split(/[/.]/).some((part) => part === stem || part === folder)) {
          return no(`${filePath} imports "${name}" from "${from}", which could not be followed to a file`);
        }
        notChanged.push(...mentions().map((l) => `${filePath}:${l}`));
        continue;
      }
      const plan = await this.parser.planRename(source, info.language, name, newName, {
        definitionLine: filePath === symbol.filePath ? symbol.startLine : null,
        modules: new Set(Object.keys(info.importBindings ?? {})),
      });
      if (plan.conflict) return no(`${filePath} ${plan.conflict}`);
      const after = applyEdits(source, plan.edits);
      if (plan.edits.length > 0) {
        if ((await this.parser.hasSyntaxError(after, info.language)) && !(await this.parser.hasSyntaxError(source, info.language))) {
          return no(`${filePath} would no longer parse`);
        }
        writes.push({ file, before: source, after });
        changed.push({ filePath, places: plan.edits.length });
      }
      const lineOf = (at: number) => source.slice(0, at).split("\n").length;
      const done = new Set(plan.edits.map((e) => lineOf(e.start)));
      notChanged.push(...mentions().filter((l) => !done.has(l)).map((l) => `${filePath}:${l}`));
    }
    const written: typeof writes = [];
    try {
      for (const w of writes) {
        written.push(w);
        await fs.writeFile(w.file, w.after, "utf-8");
      }
    } catch (err) {
      for (const w of written) await fs.writeFile(w.file, w.before, "utf-8").catch(() => undefined);
      return no((err as Error).message);
    }
    return { ok: true, changed, notChanged };
  }

  async getGraphSnapshot(repoRoot: string): Promise<GraphSnapshot> {
    await this.indexRepo(repoRoot);
    return {
      nodes: Array.from(this.graph.nodes.values()).map((n) => ({
        id: n.id,
        name: n.qualifiedName,
        kind: n.kind,
        filePath: n.filePath,
        startLine: n.startLine,
        endLine: n.endLine,
        tokensFull: n.tokensFull,
        tokensSig: n.tokensSig,
      })),
      edges: this.graph.edges,
    };
  }
}

/** True when `<repo>/.ctx-compile/index.json` exists, so indexing will be quick. */
export async function hasDiskIndex(repoRoot: string): Promise<boolean> {
  const file = path.join(path.resolve(repoRoot), DISK_CACHE_DIR, "index.json");
  return fs.access(file).then(() => true, () => false);
}

async function readDiskCache(root: string): Promise<Map<string, CachedParsedFile>> {
  try {
    const raw = await fs.readFile(path.join(root, DISK_CACHE_DIR, "index.json"), "utf-8");
    const data = JSON.parse(raw) as { version: number; files: Array<[string, CachedParsedFile]> };
    return new Map(data.version === DISK_CACHE_VERSION ? data.files : []);
  } catch {
    return new Map(); // missing or damaged: parse again
  }
}

async function writeDiskCache(
  root: string,
  files: Map<string, CachedParsedFile>
): Promise<void> {
  const dir = path.join(root, DISK_CACHE_DIR);
  const tmp = path.join(dir, `index.${process.pid}.tmp`);
  try {
    await fs.mkdir(dir, { recursive: true });
    await fs.writeFile(path.join(dir, ".gitignore"), "*\n", "utf-8");
    await fs.writeFile(
      tmp,
      JSON.stringify({ version: DISK_CACHE_VERSION, files: Array.from(files) }),
      "utf-8"
    );
    await fs.rename(tmp, path.join(dir, "index.json"));
  } catch {
    await fs.rm(tmp, { force: true }).catch(() => undefined); // the cache is only a speed-up
  }
}

function escapeRegExp(text: string): string {
  return text.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
}

/** Gives the first line the indentation of its neighbours when the caller left it out. */
function indentFirst(code: string, indent: string): string {
  return /^\s/.test(code) ? code : indent + code;
}

async function collectSourceFiles(
  rootDir: string,
  ignoreMatcher: CtxIgnoreMatcher
): Promise<CollectedFile[]> {
  const results: CollectedFile[] = [];

  async function walk(current: string): Promise<void> {
    const entries = await fs.readdir(current, { withFileTypes: true });
    if (path.basename(current) === "vendor" && entries.some((e) => VENDORED.includes(e.name))) return;
    for (const entry of entries) {
      if (IGNORE_DIRS.has(entry.name)) continue;
      const fullPath = path.join(current, entry.name);
      const relPath = path.relative(rootDir, fullPath).replace(/\\/g, "/");
      if (entry.isDirectory()) {
        if (ignoreMatcher.isIgnored(relPath, true)) continue;
        await walk(fullPath);
      } else if (entry.isFile() && detectLanguage(entry.name)) {
        if (ignoreMatcher.isIgnored(relPath, false)) continue;
        const stat = await fs.stat(fullPath);
        results.push({
          absPath: fullPath,
          relPath,
          mtimeMs: stat.mtimeMs,
          size: stat.size,
        });
      }
    }
  }

  await walk(rootDir);
  return results;
}
