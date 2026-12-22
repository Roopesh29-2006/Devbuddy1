import path from "node:path";
import type { CoChangePair } from "./gitGraph.js";
import { BUILT_IN, hasRules, moduleNames, SHARED_FOLDER } from "./languages.js";
import { joinRoutePrefix } from "./parser.js";
import type { EdgeKind, FileInfo, GraphEdge, SymbolNode } from "./types.js";

export class CodeGraph {
  readonly nodes = new Map<string, SymbolNode>();
  readonly files = new Map<string, FileInfo>();
  readonly edges: GraphEdge[] = [];
  readonly outgoing = new Map<string, GraphEdge[]>();
  readonly incoming = new Map<string, GraphEdge[]>();
  private nameToIds = new Map<string, string[]>();

  addFile(file: FileInfo, symbols: SymbolNode[]): void {
    this.files.set(file.filePath, file);
    for (const sym of symbols) {
      this.nodes.set(sym.id, sym);
      const list = this.nameToIds.get(sym.name) ?? [];
      list.push(sym.id);
      this.nameToIds.set(sym.name, list);
    }
  }

  buildEdges(coChanges: CoChangePair[]): void {
    this.edges.length = 0;
    this.outgoing.clear();
    this.incoming.clear();

    const edgeSet = new Set<string>();

    const addEdge = (
      from: string,
      to: string,
      kind: EdgeKind,
      weight: number
    ) => {
      if (from === to) return;
      const key = `${from}->${to}:${kind}`;
      if (edgeSet.has(key)) return;
      edgeSet.add(key);

      const edge: GraphEdge = { from, to, kind, weight };
      this.edges.push(edge);

      const outList = this.outgoing.get(from) ?? [];
      outList.push(edge);
      this.outgoing.set(from, outList);

      const inList = this.incoming.get(to) ?? [];
      inList.push(edge);
      this.incoming.set(to, inList);
    };

    // 1. Resolve file-level imports to target files
    const fileImportedTargets = new Map<string, Set<string>>();
    const byModule = this.filesByModule();
    for (const [filePath, info] of this.files.entries()) {
      const targets = new Set<string>();
      for (const imp of info.imports) {
        if (hasRules(info.language)) {
          for (const name of moduleNames(imp, info.language)) byModule.get(name)?.forEach((f) => targets.add(f));
          continue;
        }
        const resolved = this.resolveImportPath(filePath, imp);
        if (resolved) targets.add(resolved);
      }
      fileImportedTargets.set(filePath, targets);
    }

    // 2. Resolve cross-file mounted sub-router prefixes (FastAPI include_router / Express app.use)
    const fileMountPrefixes = new Map<string, Set<string>>();
    for (const [filePath, info] of this.files.entries()) {
      const mounts = info.routerMounts ?? [];
      if (mounts.length === 0) continue;
      const importedFiles = fileImportedTargets.get(filePath) ?? new Set<string>();
      const bindings = info.importBindings ?? {};

      for (const mount of mounts) {
        const baseName = mount.targetName.split(".")[0] ?? mount.targetName;
        let resolvedTarget: string | null = null;

        const boundSpec = bindings[baseName];
        if (boundSpec) {
          resolvedTarget = this.resolveImportPath(filePath, boundSpec);
          if (!resolvedTarget && boundSpec.includes(".")) {
            // Python `from routes.client import router as client_router` -> try module without symbol suffix
            const modOnly = boundSpec.slice(0, boundSpec.lastIndexOf("."));
            resolvedTarget = this.resolveImportPath(filePath, modOnly);
          }
        }

        // Fallback: match imported file whose stem matches target variable name
        if (!resolvedTarget) {
          const baseLower = baseName.toLowerCase().replace(/router$|bp$|routes?$/, "");
          for (const impFile of importedFiles) {
            const stem = path.posix
              .basename(impFile, path.posix.extname(impFile))
              .toLowerCase();
            if (
              stem === baseName.toLowerCase() ||
              (baseLower.length >= 2 && stem === baseLower)
            ) {
              resolvedTarget = impFile;
              break;
            }
          }
        }

        if (resolvedTarget) {
          const set = fileMountPrefixes.get(resolvedTarget) ?? new Set<string>();
          set.add(mount.prefix);
          fileMountPrefixes.set(resolvedTarget, set);
        }
      }
    }

    // 3. Symbol-level calls, type references, and cross-stack HTTP endpoint links
    const routeToHandlerIds = new Map<string, string[]>();
    const registerRouteHandler = (route: string, symId: string) => {
      const list = routeToHandlerIds.get(route) ?? [];
      if (!list.includes(symId)) {
        list.push(symId);
        routeToHandlerIds.set(route, list);
      }
    };

    for (const sym of this.nodes.values()) {
      const externalPrefixes = fileMountPrefixes.get(sym.filePath);
      const effectiveRoutes = new Set<string>(sym.definedRoutes ?? []);

      if (externalPrefixes && sym.definedRoutes && sym.definedRoutes.length > 0) {
        for (const rawRoute of sym.definedRoutes) {
          for (const prefix of externalPrefixes) {
            effectiveRoutes.add(joinRoutePrefix(prefix, rawRoute));
          }
        }
        sym.definedRoutes = Array.from(effectiveRoutes);
      }

      for (const route of effectiveRoutes) {
        registerRouteHandler(route, sym.id);
      }
    }

    for (const sym of this.nodes.values()) {
      const importedFiles =
        fileImportedTargets.get(sym.filePath) ?? new Set<string>();

      for (const refName of sym.referencedNames) {
        const candidateIds = this.nameToIds.get(refName);
        if (!candidateIds || candidateIds.length === 0) continue;

        // Prefer candidates in the same file or explicitly imported files
        const prioritized = candidateIds.filter((cid) => {
          const target = this.nodes.get(cid);
          if (!target) return false;
          return (
            target.filePath === sym.filePath ||
            importedFiles.has(target.filePath) ||
            (SHARED_FOLDER.has(sym.language) &&
              target.language === sym.language &&
              path.posix.dirname(target.filePath) === path.posix.dirname(sym.filePath))
          );
        });

        const guessed = !hasRules(sym.language)
          ? candidateIds.slice(0, 3)
          : candidateIds.length === 1 && !BUILT_IN.has(refName)
            ? candidateIds
            : [];
        const targets = prioritized.length > 0 ? prioritized : guessed;

        for (const targetId of targets) {
          const target = this.nodes.get(targetId);
          if (!target) continue;
          const isType =
            target.kind === "interface" ||
            target.kind === "type" ||
            target.kind === "enum";
          addEdge(
            sym.id,
            targetId,
            isType ? "references_type" : "calls",
            prioritized.length > 0 ? 1.0 : 0.45
          );
        }
      }

      // Cross-stack HTTP route matching (frontend fetch/axios -> backend route handlers)
      for (const calledRoute of sym.calledRoutes ?? []) {
        const exactHandlers = routeToHandlerIds.get(calledRoute);
        if (exactHandlers) {
          for (const handlerId of exactHandlers) {
            addEdge(sym.id, handlerId, "calls_endpoint", 1.25);
          }
          continue;
        }
        // Fallback: suffix match when backend uses a mounted router prefix
        for (const [defRoute, handlerIds] of routeToHandlerIds.entries()) {
          if (
            defRoute.length >= 5 &&
            (calledRoute.endsWith(defRoute) || defRoute.endsWith(calledRoute))
          ) {
            for (const handlerId of handlerIds) {
              addEdge(sym.id, handlerId, "calls_endpoint", 0.95);
            }
          }
        }
      }
    }

    // 3. Git co-change edges between primary exported symbols of co-changing files
    for (const pair of coChanges) {
      const infoA = this.files.get(pair.fileA);
      const infoB = this.files.get(pair.fileB);
      if (!infoA || !infoB) continue;

      const symsA = infoA.symbolIds.slice(0, 2);
      const symsB = infoB.symbolIds.slice(0, 2);
      for (const a of symsA) {
        for (const b of symsB) {
          addEdge(a, b, "git_cochange", pair.weight * 0.5);
          addEdge(b, a, "git_cochange", pair.weight * 0.5);
        }
      }
    }
  }

  /** Files under their own name and under their folder's name, for languages whose imports name modules. */
  private filesByModule(): Map<string, string[]> {
    const out = new Map<string, string[]>();
    for (const [file, { language }] of this.files) {
      if (!hasRules(language)) continue;
      const { name, dir } = path.posix.parse(file);
      for (const key of new Set([name, path.posix.basename(dir)])) {
        if (key) out.set(key, [...(out.get(key) ?? []), file]);
      }
    }
    return out;
  }

  /** The defining file and every file that imports it, directly or through other files. */
  filesReaching(target: string): Set<string> {
    const importers = new Map<string, string[]>();
    for (const [file, info] of this.files) {
      for (const spec of [...info.imports, ...Object.values(info.importBindings ?? {})]) {
        const to = this.resolveImportPath(file, spec);
        if (to) importers.set(to, [...(importers.get(to) ?? []), file]);
      }
    }
    const reached = new Set([target]);
    for (const file of reached) for (const f of importers.get(file) ?? []) reached.add(f);
    return reached;
  }

  /** The module `name` is imported from in `file`, when that module is not found among the indexed files. */
  unresolvedImport(file: string, source: string, name: string): string | null {
    const word = `(?<![\\w$])${name.replace(/\$/g, "\\$")}(?![\\w$])`;
    const patterns = file.endsWith(".py")
      ? [`from\\s+([\\w.]+)\\s+import\\s+(?:\\([^)]*?|[^\\n]*?)${word}`]
      : [
          `(?:import|export)\\s[^;"'\`]*?${word}[^;"'\`]*?from\\s*["']([^"']+)["']`,
          `\\{[^{}]*?${word}[^{}]*?\\}\\s*=\\s*(?:await\\s+import|require)\\s*\\(\\s*["']([^"']+)["']`,
        ];
    for (const p of patterns) {
      for (const m of source.matchAll(new RegExp(p, "g"))) {
        if (!this.resolveImportPath(file, m[1])) return m[1];
      }
    }
    return null;
  }

  private resolveImportPath(fromFile: string, specifier: string): string | null {
    const normalizedFrom = fromFile.replace(/\\/g, "/");
    const fromDir = path.posix.dirname(normalizedFrom);

    if (normalizedFrom.endsWith(".py")) {
      const cleaned = specifier.replace(/^\.+/, "").replace(/\./g, "/");
      if (!cleaned) return null;
      const topDir = normalizedFrom.includes("/")
        ? normalizedFrom.split("/")[0]
        : "";
      const candidates = [
        path.posix.normalize(path.posix.join(fromDir, `${cleaned}.py`)),
        path.posix.normalize(path.posix.join(fromDir, cleaned, "__init__.py")),
        `${cleaned}.py`,
        `${cleaned}/__init__.py`,
        ...(topDir
          ? [`${topDir}/${cleaned}.py`, `${topDir}/${cleaned}/__init__.py`]
          : []),
      ];
      for (const cand of candidates) {
        if (this.files.has(cand)) return cand;
      }
      return null;
    }

    if (normalizedFrom.endsWith(".java")) {
      const suffix = `${specifier.replace(/\./g, "/")}.java`;
      for (const file of this.files.keys()) {
        if (file === suffix || file.endsWith(`/${suffix}`)) return file;
      }
      return null;
    }

    const stripped = specifier.replace(/\.(js|jsx|mjs|cjs)$/, "");
    const bases: string[] = [];
    if (specifier.startsWith(".")) {
      bases.push(path.posix.normalize(path.posix.join(fromDir, stripped)));
    } else if (/^[@~]\//.test(specifier)) {
      // The usual "@/lib/db" alias: from the project's src folder or its root, nearest first.
      for (let dir = fromDir; ; dir = path.posix.dirname(dir)) {
        bases.push(path.posix.join(dir, "src", stripped.slice(2)), path.posix.join(dir, stripped.slice(2)));
        if (dir === "." || dir === "/") break;
      }
    }

    const candidates = bases.flatMap((base) => [
      base,
      `${base}.ts`,
      `${base}.tsx`,
      `${base}.js`,
      `${base}.jsx`,
      `${base}.py`,
      `${base}/index.ts`,
      `${base}/index.tsx`,
      `${base}/index.js`,
    ]);

    for (const cand of candidates) {
      if (this.files.has(cand)) return cand;
    }
    return null;
  }

  /**
   * Computes initial seed scores for symbols using IDF-weighted keyword matching,
   * multi-token coverage bonuses, and explicit focus hints.
   */
  findSeeds(
    task: string,
    focusFiles: string[] = [],
    focusSymbols: string[] = []
  ): Map<string, number> {
    const queryTokens = tokenizeQuery(task);
    const focusFileSet = new Set(
      focusFiles.map((f) => f.replace(/\\/g, "/").toLowerCase())
    );
    const focusSymSet = new Set(focusSymbols.map((s) => s.toLowerCase()));

    // Compute IDF weights across all symbols so rare domain terms outweigh generic words
    const totalNodes = Math.max(1, this.nodes.size);
    const tokenIdf = new Map<string, number>();
    const preparedNodes = Array.from(this.nodes.values()).map((sym) => {
      const lowerName = sym.name.toLowerCase();
      const lowerQual = sym.qualifiedName.toLowerCase();
      const lowerPath = sym.filePath.toLowerCase();
      const nameTokens = tokenizeQuery(sym.name);
      const pathTokens = tokenizeQuery(sym.filePath);
      const bodyLower = sym.body.toLowerCase();
      return {
        sym,
        lowerName,
        lowerQual,
        lowerPath,
        nameTokens,
        pathTokens,
        bodyLower,
      };
    });

    for (const qt of queryTokens) {
      let df = 0;
      for (const item of preparedNodes) {
        if (
          item.lowerName.includes(qt) ||
          item.lowerPath.includes(qt) ||
          item.bodyLower.includes(qt)
        ) {
          df++;
        }
      }
      const idf = Math.log(1 + totalNodes / (1 + df));
      tokenIdf.set(qt, Math.max(0.6, Math.min(3.5, idf)));
    }

    const scores = new Map<string, number>();

    for (const item of preparedNodes) {
      const { sym, lowerName, lowerQual, lowerPath, nameTokens, pathTokens, bodyLower } =
        item;
      let score = 0;
      let matchedTokens = 0;

      if (focusSymSet.has(lowerName) || focusSymSet.has(lowerQual)) {
        score += 6.0;
      }
      if (
        Array.from(focusFileSet).some(
          (ff) => lowerPath === ff || lowerPath.endsWith(`/${ff}`)
        )
      ) {
        score += 3.5;
      }

      for (const qt of queryTokens) {
        const idf = tokenIdf.get(qt) ?? 1.0;
        let tokenMatched = false;

        if (lowerName === qt || lowerQual === qt) {
          score += 4.5 * idf;
          tokenMatched = true;
        } else if (nameTokens.includes(qt)) {
          score += 2.4 * idf;
          tokenMatched = true;
        } else if (lowerName.includes(qt)) {
          score += 1.4 * idf;
          tokenMatched = true;
        }

        if (pathTokens.includes(qt) || lowerPath.includes(qt)) {
          score += 1.6 * idf;
          tokenMatched = true;
        }

        if (bodyLower.includes(qt)) {
          score += 0.45 * idf;
          tokenMatched = true;
        }

        if (tokenMatched) matchedTokens++;
      }

      if (score > 0) {
        if (matchedTokens > 1) {
          score *= 1 + 0.45 * (matchedTokens - 1);
        }
        if (sym.exported) score *= 1.1;
        // Downrank test/QA files unless the user's task explicitly asks about tests
        const taskAsksForTests = /\b(test|tests|spec|qa|benchmark)\b/i.test(task);
        const isTestFile =
          /(?:^|\/)(?:tests?|__tests__|qa|specs?)\//i.test(sym.filePath) ||
          /\.(?:test|spec)\.[jt]sx?$|_(?:test|spec)\.(?:go|rb|py)$/i.test(sym.filePath) ||
          /Tests?\.(?:java|kt|cs|swift|php)$/.test(sym.filePath);
        if (isTestFile && !taskAsksForTests) {
          score *= 0.35;
        }
        scores.set(sym.id, score);
      }
    }

    // Fallback: if no keyword matched, seed exported symbols evenly
    if (scores.size === 0) {
      for (const sym of this.nodes.values()) {
        scores.set(sym.id, sym.exported ? 1.0 : 0.4);
      }
    }

    // Normalize seed distribution to sum to 1
    let total = 0;
    for (const v of scores.values()) total += v;
    if (total > 0) {
      for (const [k, v] of scores.entries()) {
        scores.set(k, v / total);
      }
    }

    return scores;
  }

  /**
   * Runs Personalized PageRank starting from the seed distribution.
   * Traverses both outgoing (callees/types) and damped incoming (callers) edges.
   */
  personalizedPageRank(
    seeds: Map<string, number>,
    damping = 0.85,
    iterations = 20
  ): Map<string, number> {
    const ids = Array.from(this.nodes.keys());
    if (ids.length === 0) return new Map();

    let rank = new Map<string, number>();
    for (const id of ids) {
      rank.set(id, seeds.get(id) ?? 0);
    }

    for (let iter = 0; iter < iterations; iter++) {
      const next = new Map<string, number>();
      for (const id of ids) {
        next.set(id, (1 - damping) * (seeds.get(id) ?? 0));
      }

      for (const id of ids) {
        const currentRank = rank.get(id) ?? 0;
        if (currentRank === 0) continue;

        const outEdges = this.outgoing.get(id) ?? [];
        const inEdges = this.incoming.get(id) ?? [];

        // Combine outgoing (weight 1.0) and incoming callers (weight 0.55)
        const neighbors: Array<{ target: string; w: number }> = [];
        let totalW = 0;

        for (const e of outEdges) {
          neighbors.push({ target: e.to, w: e.weight });
          totalW += e.weight;
        }
        for (const e of inEdges) {
          const w = e.weight * 0.55;
          neighbors.push({ target: e.from, w });
          totalW += w;
        }

        if (totalW === 0) {
          // Dangling node teleports back to seeds
          for (const [seedId, seedVal] of seeds.entries()) {
            next.set(seedId, (next.get(seedId) ?? 0) + damping * currentRank * seedVal);
          }
        } else {
          for (const nb of neighbors) {
            const contrib = damping * currentRank * (nb.w / totalW);
            next.set(nb.target, (next.get(nb.target) ?? 0) + contrib);
          }
        }
      }

      rank = next;
    }

    // Damp generic high-in-degree utility hubs (e.g. theme/request helpers)
    // so they cannot drown out direct task seeds or cross-stack endpoints.
    for (const id of ids) {
      const inDegree = this.incoming.get(id)?.length ?? 0;
      if (inDegree > 0) {
        const damped = (rank.get(id) ?? 0) / Math.pow(1 + inDegree / 6, 0.55);
        rank.set(id, damped);
      }
    }

    return rank;
  }
}

export function tokenizeQuery(text: string): string[] {
  const raw = text
    .replace(/([a-z0-9])([A-Z])/g, "$1 $2")
    .toLowerCase()
    .split(/[^a-z0-9]+/)
    .filter((t) => t.length >= 2);

  const stopWords = new Set([
    "the",
    "and",
    "for",
    "with",
    "that",
    "this",
    "from",
    "into",
    "when",
    "where",
    "how",
    "what",
    "which",
    "add",
    "fix",
    "update",
    "create",
    "make",
    "use",
    "src",
    "ts",
    "js",
    "py",
  ]);

  return Array.from(new Set(raw.filter((t) => !stopWords.has(t))));
}
