import { createRequire } from "node:module";
import path from "node:path";
import Parser from "web-tree-sitter";
import { bodyNode, findDeclarations, findImports, GRAMMAR_FILES, HASH_COMMENTS, hasRules, usedNames } from "./languages.js";
import { countTokens } from "./tokenizer.js";
import { planFileRename, type FileRename } from "./rename.js";
import { normalizeRoutePath } from "./routePath.js";
import { readGuards, type FileGuards } from "./guards.js";
import { loopedCalls, type LoopedCall } from "./pages.js";
import type {
  RouterMount,
  SupportedLanguage,
  SymbolKind,
  SymbolNode,
} from "./types.js";

const require = createRequire(import.meta.url);

type SyntaxNode = Parser.SyntaxNode;

export interface ParsedFileResult {
  language: SupportedLanguage;
  imports: string[];
  importBindings: Record<string, string>;
  routerMounts: RouterMount[];
  symbols: SymbolNode[];
  rawTokens: number;
}

export class AstParser {
  private initialized = false;
  private languages = new Map<SupportedLanguage, Parser.Language>();
  private parser: Parser | null = null;

  async init(): Promise<void> {
    if (this.initialized) return;
    await Parser.init();
    this.parser = new Parser();
    this.initialized = true;
  }

  private async getLanguage(lang: SupportedLanguage): Promise<Parser.Language> {
    await this.init();
    const cached = this.languages.get(lang);
    if (cached) return cached;

    const wasmsPkgDir = path.dirname(
      require.resolve("tree-sitter-wasms/package.json")
    );
    const wasmPath = path.join(wasmsPkgDir, "out", GRAMMAR_FILES[lang]);
    const loaded = await Parser.Language.load(wasmPath);
    this.languages.set(lang, loaded);
    return loaded;
  }

  /** True when tree-sitter finds a syntax error in `source`. */
  async hasSyntaxError(
    source: string,
    language: SupportedLanguage
  ): Promise<boolean> {
    const lang = await this.getLanguage(language);
    if (!this.parser) throw new Error("AstParser failed to initialize");
    this.parser.setLanguage(lang);
    const tree = this.parser.parse(source);
    const bad = tree.rootNode.hasError;
    tree.delete();
    return bad;
  }

  async planRename(
    source: string,
    language: SupportedLanguage,
    name: string,
    newName: string,
    options: Parameters<typeof planFileRename>[4]
  ): Promise<FileRename> {
    const lang = await this.getLanguage(language);
    if (!this.parser) throw new Error("AstParser failed to initialize");
    this.parser.setLanguage(lang);
    const tree = this.parser.parse(source);
    const plan = planFileRename(tree.rootNode, language, name, newName, options);
    tree.delete();
    return plan;
  }

  /** Calls that wait for something inside a loop; see `loopedCalls`. */
  async loopedCalls(source: string, language: SupportedLanguage): Promise<LoopedCall[]> {
    return this.readTree(source, language, loopedCalls);
  }

  /** Who a file lets reach its pages; see `readGuards`. */
  async guards(source: string, language: SupportedLanguage): Promise<FileGuards> {
    return this.readTree(source, language, readGuards);
  }

  private async readTree<T>(
    source: string,
    language: SupportedLanguage,
    read: (root: SyntaxNode, language: SupportedLanguage) => T
  ): Promise<T> {
    const lang = await this.getLanguage(language);
    if (!this.parser) throw new Error("AstParser failed to initialize");
    this.parser.setLanguage(lang);
    const tree = this.parser.parse(source);
    const result = read(tree.rootNode, language);
    tree.delete();
    return result;
  }

  async parseFile(
    relativeFilePath: string,
    source: string,
    language: SupportedLanguage
  ): Promise<ParsedFileResult> {
    const lang = await this.getLanguage(language);
    if (!this.parser) {
      throw new Error("AstParser failed to initialize");
    }
    this.parser.setLanguage(lang);
    const tree = this.parser.parse(source);
    const lines = source.split(/\r?\n/);

    if (hasRules(language)) {
      const parsed = {
        language,
        imports: findImports(tree.rootNode, language).filter(Boolean),
        importBindings: {},
        routerMounts: [],
        symbols: extractByRules(tree.rootNode, relativeFilePath, language, lines),
        rawTokens: countTokens(source),
      };
      tree.delete();
      return parsed;
    }

    const imports = extractImports(tree.rootNode, language);
    const importBindings = extractImportBindings(source, language);
    const routerPrefixes = extractRouterPrefixes(source, language);
    const routerMounts = extractRouterMounts(source, language);
    const symbols: SymbolNode[] = [];

    if (language === "java") {
      extractJavaSymbols(tree.rootNode, relativeFilePath, lines, symbols);
    } else if (language === "python") {
      extractPythonSymbols(
        tree.rootNode,
        relativeFilePath,
        lines,
        symbols,
        routerPrefixes
      );
    } else {
      extractTsJsSymbols(
        tree.rootNode,
        relativeFilePath,
        language,
        lines,
        symbols,
        routerPrefixes
      );
    }

    tree.delete();

    return {
      language,
      imports,
      importBindings,
      routerMounts,
      symbols,
      rawTokens: countTokens(source),
    };
  }
}

function extractImports(root: SyntaxNode, language: SupportedLanguage): string[] {
  const imports = new Set<string>();

  function walk(node: SyntaxNode): void {
    if (language === "python") {
      if (node.type === "import_from_statement") {
        const mod = node.childForFieldName("module_name");
        if (mod) imports.add(mod.text);
      } else if (node.type === "import_statement") {
        for (const child of node.namedChildren) {
          if (child.type === "dotted_name" || child.type === "aliased_import") {
            const nameNode =
              child.type === "aliased_import"
                ? child.childForFieldName("name")
                : child;
            if (nameNode) imports.add(nameNode.text);
          }
        }
      }
    } else if (language === "java") {
      if (node.type === "import_declaration" && node.namedChildren[0]) {
        imports.add(node.namedChildren[0].text);
      }
    } else {
      if (node.type === "import_statement" || node.type === "export_statement") {
        const sourceNode = node.childForFieldName("source");
        if (sourceNode) {
          imports.add(stripQuotes(sourceNode.text));
        }
      } else if (node.type === "call_expression") {
        const fn = node.childForFieldName("function");
        const args = node.childForFieldName("arguments");
        if (fn && (fn.text === "require" || fn.text === "import") && args) {
          const firstArg = args.namedChildren[0];
          if (firstArg?.type === "string") {
            imports.add(stripQuotes(firstArg.text));
          }
        }
      }
    }

    for (const child of node.namedChildren) {
      walk(child);
    }
  }

  walk(root);
  return Array.from(imports);
}

function stripQuotes(text: string): string {
  return text.replace(/^['"`]|['"`]$/g, "");
}

function getLeadingDocComment(lines: string[], startRow: number, hash = true): string {
  const collected: string[] = [];
  let row = startRow - 1;
  let inBlockComment = false;

  while (row >= 0) {
    const trimmed = lines[row].trim();
    if (!trimmed) {
      if (collected.length > 0) break;
      row--;
      continue;
    }

    if (trimmed.endsWith("*/")) {
      inBlockComment = true;
      collected.unshift(lines[row]);
      if (trimmed.startsWith("/*")) {
        inBlockComment = false;
        break;
      }
      row--;
      continue;
    }

    if (inBlockComment) {
      collected.unshift(lines[row]);
      if (trimmed.startsWith("/*")) {
        inBlockComment = false;
        break;
      }
      row--;
      continue;
    }

    if (trimmed.startsWith("//") || (hash && trimmed.startsWith("#"))) {
      collected.unshift(lines[row]);
      row--;
      continue;
    }

    break;
  }

  return collected.join("\n");
}

/** `x: Name`, `<Name/>`, `extends Name`, and `use(name)`, where a function is handed over instead of called. */
const USES_NAME =
  /^(?:type_annotation|jsx_opening_element|jsx_self_closing_element|extends_clause|class_heritage|arguments|argument_list)$/;

function collectReferencedNames(node: SyntaxNode, selfName: string): string[] {
  const refs = new Set<string>();
  const skip = new Set([
    selfName,
    "string",
    "number",
    "boolean",
    "void",
    "any",
    "unknown",
    "never",
    "null",
    "undefined",
    "Promise",
    "Array",
    "Record",
    "Map",
    "Set",
    "Error",
    "console",
    "Math",
    "JSON",
    "Object",
    "self",
    "this",
  ]);

  function walk(n: SyntaxNode): void {
    if (n.type === "call_expression") {
      const fn = n.childForFieldName("function");
      if (fn) {
        if (fn.type === "identifier") {
          refs.add(fn.text);
        } else if (fn.type === "member_expression" || fn.type === "attribute") {
          const prop =
            fn.childForFieldName("property") ?? fn.childForFieldName("attribute");
          if (prop) refs.add(prop.text);
        }
      }
    } else if (n.type === "method_invocation") {
      const called = n.childForFieldName("name");
      if (called) refs.add(called.text);
    } else if (n.type === "new_expression") {
      const ctor = n.childForFieldName("constructor");
      if (ctor?.type === "identifier") {
        refs.add(ctor.text);
      }
    } else if (n.type === "type_identifier" || (n.type === "identifier" && USES_NAME.test(n.parent?.type ?? ""))) {
      refs.add(n.text);
    }

    for (const child of n.namedChildren) {
      walk(child);
    }
  }

  walk(node);
  return Array.from(refs).filter((r) => r.length > 1 && !skip.has(r));
}

export function joinRoutePrefix(prefix: string, routePath: string): string {
  const normPrefix = normalizeRoutePath(prefix);
  const normRoute = normalizeRoutePath(routePath);
  if (normPrefix === "/") return normRoute;
  if (normRoute === "/") return normPrefix;
  if (
    normRoute === normPrefix ||
    normRoute.startsWith(`${normPrefix}/`)
  ) {
    return normRoute;
  }
  return normalizeRoutePath(`${normPrefix}${normRoute}`);
}

function extractImportBindings(
  source: string,
  language: SupportedLanguage
): Record<string, string> {
  const bindings: Record<string, string> = {};

  if (language === "python") {
    // from pkg.mod import router as client_router, other
    const fromRe =
      /^\s*from\s+([a-zA-Z0-9_.]+)\s+import\s+([^\n#]+)/gm;
    let m: RegExpExecArray | null;
    while ((m = fromRe.exec(source)) !== null) {
      const mod = m[1];
      const namesPart = m[2].replace(/[()]/g, "");
      for (const rawItem of namesPart.split(",")) {
        const trimmed = rawItem.trim();
        if (!trimmed || trimmed === "*") continue;
        const aliasMatch = /^([a-zA-Z0-9_]+)\s+as\s+([a-zA-Z0-9_]+)$/.exec(
          trimmed
        );
        if (aliasMatch) {
          bindings[aliasMatch[2]] = `${mod}.${aliasMatch[1]}`;
        } else {
          bindings[trimmed] = `${mod}.${trimmed}`;
        }
      }
    }

    // import pkg.mod as alias
    const impRe = /^\s*import\s+([a-zA-Z0-9_.]+)(?:\s+as\s+([a-zA-Z0-9_]+))?/gm;
    while ((m = impRe.exec(source)) !== null) {
      const mod = m[1];
      const local = m[2] ?? mod.split(".").pop() ?? mod;
      bindings[local] = mod;
    }
  } else {
    // import defaultRouter from "./routes/client.js"
    const defaultRe =
      /import\s+([a-zA-Z_$][a-zA-Z0-9_$]*)\s+from\s+["']([^"']+)["']/g;
    let m: RegExpExecArray | null;
    while ((m = defaultRe.exec(source)) !== null) {
      bindings[m[1]] = m[2];
    }

    // import { router as clientRouter, adminRouter } from "./routes/client.js"
    const namedRe =
      /import\s*\{([^}]+)\}\s*from\s*["']([^"']+)["']/g;
    while ((m = namedRe.exec(source)) !== null) {
      const spec = m[2];
      for (const rawItem of m[1].split(",")) {
        const trimmed = rawItem.trim();
        if (!trimmed) continue;
        const aliasMatch = /^([a-zA-Z_$][a-zA-Z0-9_$]*)\s+as\s+([a-zA-Z_$][a-zA-Z0-9_$]*)$/.exec(
          trimmed
        );
        if (aliasMatch) {
          bindings[aliasMatch[2]] = spec;
        } else {
          bindings[trimmed] = spec;
        }
      }
    }

    // const clientRouter = require("./routes/client")
    const reqRe =
      /(?:const|let|var)\s+([a-zA-Z_$][a-zA-Z0-9_$]*)\s*=\s*require\(\s*["']([^"']+)["']\s*\)/g;
    while ((m = reqRe.exec(source)) !== null) {
      bindings[m[1]] = m[2];
    }
  }

  return bindings;
}

function extractRouterPrefixes(
  source: string,
  language: SupportedLanguage
): Map<string, string> {
  const prefixes = new Map<string, string>();
  if (language === "python") {
    // router = APIRouter(prefix="/api/client", ...)
    const apiRouterRe =
      /\b([a-zA-Z_][a-zA-Z0-9_]*)\s*=\s*APIRouter\([\s\S]*?prefix\s*=\s*["'](\/[^"']*)["'][^)]*\)/g;
    let m: RegExpExecArray | null;
    while ((m = apiRouterRe.exec(source)) !== null) {
      prefixes.set(m[1], normalizeRoutePath(m[2]));
    }

    // bp = Blueprint("client", __name__, url_prefix="/api/client")
    const bpRe =
      /\b([a-zA-Z_][a-zA-Z0-9_]*)\s*=\s*Blueprint\([\s\S]*?url_prefix\s*=\s*["'](\/[^"']*)["'][^)]*\)/g;
    while ((m = bpRe.exec(source)) !== null) {
      prefixes.set(m[1], normalizeRoutePath(m[2]));
    }
  }
  return prefixes;
}

/** The rest of a call's arguments, from `from` to its closing bracket, split at the top-level commas. */
function splitArguments(source: string, from: number): string[] {
  const args: string[] = [];
  let depth = 0;
  let start = from;
  let quote = "";
  for (let i = from; i < Math.min(source.length, from + 2000); i++) {
    const c = source[i];
    if (quote) {
      if (c === "\\") i++;
      else if (c === quote) quote = "";
    } else if (c === '"' || c === "'" || c === "`") quote = c;
    else if ("([{".includes(c)) depth++;
    else if (depth > 0 && ")]}".includes(c)) depth--;
    else if (depth === 0 && (c === "," || c === ")")) {
      args.push(source.slice(start, i).trim());
      if (c === ")") return args;
      start = i + 1;
    }
  }
  return args;
}

function extractRouterMounts(
  source: string,
  language: SupportedLanguage
): RouterMount[] {
  const mounts: RouterMount[] = [];
  const seen = new Set<string>();

  const pushMount = (targetName: string, rawPrefix: string, spec?: string) => {
    const prefix = normalizeRoutePath(rawPrefix);
    const key = `${targetName}::${prefix}`;
    if (seen.has(key)) return;
    seen.add(key);
    mounts.push({ targetName, prefix, ...(spec ? { spec } : {}) });
  };

  if (language === "python") {
    // app.include_router(client_router, prefix="/api/client")
    // app.include_router(client_routes.router, prefix="/api/client")
    const incRe =
      /\binclude_router\(\s*([a-zA-Z_][a-zA-Z0-9_.]*)\s*,[\s\S]*?prefix\s*=\s*["'](\/[^"']*)["'][^)]*\)/g;
    let m: RegExpExecArray | null;
    while ((m = incRe.exec(source)) !== null) {
      pushMount(m[1], m[2]);
    }

    // app.register_blueprint(client_bp, url_prefix="/api/client")
    const regBpRe =
      /\bregister_blueprint\(\s*([a-zA-Z_][a-zA-Z0-9_.]*)\s*,[\s\S]*?url_prefix\s*=\s*["'](\/[^"']*)["'][^)]*\)/g;
    while ((m = regBpRe.exec(source)) !== null) {
      pushMount(m[1], m[2]);
    }
  } else {
    // Express: app.use("/api/client", clientRouter), app.use("/api", requireRole("admin"), require("./admin"))
    const useRe = /\b(?:app|api|server|\w*[rR]outer)\.(?:use|route)\(\s*["'](\/[^"']*)["']\s*,/g;
    let m: RegExpExecArray | null;
    while ((m = useRe.exec(source)) !== null) {
      for (const candidate of splitArguments(source, m.index + m[0].length)) {
        const required = /^require\(\s*["']([^"']+)["']\s*\)(?:\.\w+)*$/.exec(candidate)?.[1];
        if (required) pushMount(required, m[1], required);
        else if (/^[a-zA-Z_$][a-zA-Z0-9_$.]*$/.test(candidate)) pushMount(candidate, m[1]);
      }
    }
  }

  return mounts;
}

function extractRoutesFromText(
  text: string,
  routerPrefixes: Map<string, string> = new Map()
): {
  definedRoutes: string[];
  calledRoutes: string[];
} {
  const defined = new Set<string>();
  const called = new Set<string>();

  const pyDecoRe =
    /@([a-zA-Z_][a-zA-Z0-9_]*)\.(?:get|post|put|patch|delete|api_route|route)\(\s*["'](\/[^"']*)["']/gi;
  let m: RegExpExecArray | null;
  while ((m = pyDecoRe.exec(text)) !== null) {
    const varName = m[1];
    const rawPath = m[2];
    if (!rawPath) continue;
    const prefix = routerPrefixes.get(varName);
    if (prefix) {
      defined.add(joinRoutePrefix(prefix, rawPath));
    } else if (/^(?:app|router|blueprint|bp)$/i.test(varName) || varName.toLowerCase().includes("router")) {
      defined.add(normalizeRoutePath(rawPath));
    }
  }

  const jsRouteRe =
    /\b([a-zA-Z_$][a-zA-Z0-9_$]*)\.(?:get|post|put|patch|delete|all|use)\(\s*["'](\/[^"']*)["']/gi;
  while ((m = jsRouteRe.exec(text)) !== null) {
    const varName = m[1];
    const rawPath = m[2];
    if (!rawPath) continue;
    if (/^(?:app|router)$/i.test(varName) || varName.toLowerCase().includes("router")) {
      defined.add(normalizeRoutePath(rawPath));
    }
  }

  const callPatterns = [
    /(?:fetch|apiRequest|request|axios(?:\.[a-z]+)?)\(\s*(?:`[^`]*?|\'[^\']*?|"[^"]*?)(\/(?:api|v\d+)\/[a-zA-Z0-9_./:${}-]*)/gi,
    /["'`](\/(?:api|v\d+)\/[a-zA-Z0-9_./:${}-]+)["'`]/gi,
  ];

  for (const re of callPatterns) {
    while ((m = re.exec(text)) !== null) {
      if (m[1]) {
        const norm = normalizeRoutePath(m[1]);
        if (!defined.has(norm)) {
          called.add(norm);
        }
      }
    }
  }

  return {
    definedRoutes: Array.from(defined),
    calledRoutes: Array.from(called),
  };
}

function makeSkeletonFromNode(
  body: string,
  language: SupportedLanguage,
  tokensFull: number
): string {
  if (tokensFull <= 450) return body;

  const lines = body.split(/\r?\n/);
  if (lines.length <= 28) return body;

  const ellipsis = language === "python" ? "    # ..." : language === "ruby" ? "  # ..." : "  // ...";
  const selectedIndices = new Set<number>();

  // Always keep leading header / docstring / decorators / signature lines
  const headerCap = Math.min(12, lines.length);
  for (let i = 0; i < headerCap; i++) {
    selectedIndices.add(i);
  }

  const signalRe = hasRules(language)
    ? /^\s*(?:(?:pub|public|private|protected|internal|static|override|async|func|fun|fn|def|class|struct|impl|trait|interface|return|throw|raise|panic|defer|if|for|foreach|while|switch|match|when|case|guard|catch|rescue)\b|@)/
    : /\b(def |async def |class |function |async function |const handle|export |return |throw |raise |await )|\b(?:for|while)\b.*[({:]|fetch\(|apiRequest\(|axios\.|\/api\/|@(?:app|router|blueprint|bp)\./;

  for (let i = headerCap; i < lines.length; i++) {
    if (selectedIndices.size >= 38) break;
    if (signalRe.test(lines[i])) {
      selectedIndices.add(i);
    }
  }

  // Always include closing line if short
  if (lines.length > 1) {
    selectedIndices.add(lines.length - 1);
  }

  const sorted = Array.from(selectedIndices).sort((a, b) => a - b);
  const out: string[] = [];
  let prev = -1;
  let approxChars = 0;

  for (const idx of sorted) {
    if (prev !== -1 && idx > prev + 1) {
      out.push(ellipsis);
      approxChars += ellipsis.length + 1;
    }
    const line = lines[idx];
    out.push(line);
    approxChars += line.length + 1;
    prev = idx;
    if (approxChars >= 1400) {
      out.push(ellipsis);
      break;
    }
  }

  return out.join("\n");
}

function makeSignatureFromNode(
  node: SyntaxNode,
  docComment: string,
  language: SupportedLanguage
): string {
  const inner = bodyNode(node);
  let header: string;

  if (inner) {
    const offset = inner.startIndex - node.startIndex;
    header = node.text.slice(0, offset).trimEnd();
    if (language === "python") {
      header = header.endsWith(":") ? `${header} ...` : `${header}: ...`;
    } else if (language === "ruby") {
      header = `${header} # ...`;
    } else {
      header = `${header} { /* ... */ }`;
    }
  } else {
    const firstLine = node.text.split(/\r?\n/)[0] ?? node.text;
    header = firstLine.trimEnd();
    if (hasRules(language) && header.endsWith("{")) header += " /* ... */ }";
  }

  return docComment ? `${docComment}\n${header}` : header;
}

function makeTypeStubFromNode(
  node: SyntaxNode,
  kind: SymbolKind,
  signature: string
): string {
  if (kind === "interface" || kind === "type" || kind === "enum") {
    const lines = node.text.split(/\r?\n/);
    if (lines.length <= 6) return node.text;
    return [...lines.slice(0, 5), "  // ... }", "}"].join("\n");
  }
  if (kind === "class" && node.type.endsWith("_declaration") && /^\s*@/.test(node.text)) {
    // Java: the first line is an annotation, so take the declaration line instead
    return signature.split(/\r?\n/).pop() ?? signature;
  }
  if (kind === "class") {
    const firstLine = node.text.split(/\r?\n/)[0] ?? node.text;
    return `${firstLine.replace(/\{[\s\S]*$/, "").trim()} { /* class */ }`;
  }
  return signature.split(/\r?\n/).pop() ?? signature;
}

function isFunctionNode(node: SyntaxNode): boolean {
  return (
    node.type === "arrow_function" ||
    node.type === "function_expression" ||
    node.type === "function"
  );
}

function wrapsMultiLineFunction(value: SyntaxNode): boolean {
  if (value.type !== "call_expression") return false;
  if (value.endPosition.row - value.startPosition.row < 2) return false;
  const args = value.childForFieldName("arguments");
  return Boolean(args?.namedChildren.some(isFunctionNode));
}

/** `GET /api/orders` for `app.get("/api/orders", handler)` with an inline handler, else null. */
function inlineRouteName(call: SyntaxNode | undefined): string | null {
  if (call?.type !== "call_expression") return null;
  const fn = call.childForFieldName("function");
  const args = call.childForFieldName("arguments")?.namedChildren ?? [];
  if (fn?.type !== "member_expression") return null;
  const target = fn.childForFieldName("object")?.text ?? "";
  const verb = fn.childForFieldName("property")?.text ?? "";
  if (!/^(?:app|api|server|fastify)$/i.test(target) && !/router$/i.test(target)) {
    return null;
  }
  if (!/^(?:get|post|put|patch|delete|all)$/.test(verb)) return null;
  const routePath = args[0]?.type === "string" ? stripQuotes(args[0].text) : "";
  if (!routePath.startsWith("/") || !args.slice(1).some(isFunctionNode)) return null;
  return `${verb.toUpperCase()} ${routePath}`;
}

const JAVA_KINDS: Record<string, SymbolKind> = {
  class_declaration: "class",
  record_declaration: "class",
  interface_declaration: "interface",
  enum_declaration: "enum",
  method_declaration: "method",
  constructor_declaration: "method",
};

/** Spring mapping paths on one declaration, e.g. `@GetMapping("/orders")` -> ["/orders"]. */
function springPaths(node: SyntaxNode): { mapped: boolean; paths: string[] } {
  const modifiers = node.namedChildren.find((c) => c.type === "modifiers")?.text ?? "";
  const m = /@(?:Request|Get|Post|Put|Patch|Delete)Mapping\b(?:\(([^)]*)\))?/.exec(modifiers);
  if (!m) return { mapped: false, paths: [] };
  const paths = Array.from((m[1] ?? "").matchAll(/"(\/[^"]*)"/g), (p) => p[1]);
  return { mapped: true, paths };
}

function extractJavaSymbols(
  root: SyntaxNode,
  filePath: string,
  lines: string[],
  out: SymbolNode[]
): void {
  function walk(node: SyntaxNode, owner = "", prefixes: string[] = []): void {
    const kind = JAVA_KINDS[node.type];
    if (!kind) {
      for (const child of node.namedChildren) walk(child, owner, prefixes);
      return;
    }

    const name = node.childForFieldName("name")?.text ?? "Anonymous";
    const qualifiedName = owner ? `${owner}.${name}` : name;
    const startLine = node.startPosition.row + 1;
    const docComment = getLeadingDocComment(lines, node.startPosition.row);
    const body = docComment ? `${docComment}\n${node.text}` : node.text;
    const signature = makeSignatureFromNode(node, docComment, "java");
    const typeStub = makeTypeStubFromNode(node, kind, signature);
    const tokensFull = countTokens(body);
    const skeleton = makeSkeletonFromNode(body, "java", tokensFull);
    const spring = springPaths(node);
    const definedRoutes: string[] = [];
    if (kind === "method" && spring.mapped) {
      for (const prefix of prefixes.length ? prefixes : ["/"]) {
        for (const p of spring.paths.length ? spring.paths : ["/"]) {
          definedRoutes.push(joinRoutePrefix(prefix, p));
        }
      }
    }

    out.push({
      id: `${filePath}::${qualifiedName}:${startLine}`,
      name,
      qualifiedName,
      kind,
      language: "java",
      filePath,
      startLine,
      endLine: node.endPosition.row + 1,
      exported: /\bpublic\b/.test(node.text.slice(0, node.text.indexOf(name))),
      docComment,
      body,
      skeleton,
      signature,
      typeStub,
      tokensFull,
      tokensSkeleton: countTokens(skeleton),
      tokensSig: countTokens(signature),
      tokensStub: countTokens(typeStub),
      referencedNames: collectReferencedNames(node, name),
      ...(definedRoutes.length > 0 ? { definedRoutes } : {}),
    });

    if (kind === "method") return;
    const bodyNode = node.childForFieldName("body");
    for (const child of bodyNode?.namedChildren ?? []) {
      walk(child, qualifiedName, spring.paths);
    }
  }

  walk(root);
}

function extractByRules(root: SyntaxNode, filePath: string, language: SupportedLanguage, lines: string[]): SymbolNode[] {
  return findDeclarations(root, language).map(({ node, name, qualifiedName, kind, exported }) => {
    const startLine = node.startPosition.row + 1;
    const docComment = getLeadingDocComment(lines, node.startPosition.row, HASH_COMMENTS.has(language));
    const body = docComment ? `${docComment}\n${node.text}` : node.text;
    const signature = makeSignatureFromNode(node, docComment, language);
    const typeStub = makeTypeStubFromNode(node, kind, signature);
    const tokensFull = countTokens(body);
    const skeleton = makeSkeletonFromNode(body, language, tokensFull);
    const { definedRoutes, calledRoutes } = extractRoutesFromText(node.text);
    return {
      id: `${filePath}::${qualifiedName}:${startLine}`,
      name,
      qualifiedName,
      kind,
      language,
      filePath,
      startLine,
      endLine: node.endPosition.row + 1,
      exported,
      docComment,
      body,
      skeleton,
      signature,
      typeStub,
      tokensFull,
      tokensSkeleton: countTokens(skeleton),
      tokensSig: countTokens(signature),
      tokensStub: countTokens(typeStub),
      referencedNames: usedNames(node, name),
      ...(definedRoutes.length > 0 ? { definedRoutes } : {}),
      ...(calledRoutes.length > 0 ? { calledRoutes } : {}),
    };
  });
}

function extractTsJsSymbols(
  root: SyntaxNode,
  filePath: string,
  language: SupportedLanguage,
  lines: string[],
  out: SymbolNode[],
  routerPrefixes: Map<string, string>
): void {
  function pushSymbol(
    node: SyntaxNode,
    name: string,
    qualifiedName: string,
    kind: SymbolKind,
    exported: boolean
  ): void {
    const startLine = node.startPosition.row + 1;
    const endLine = node.endPosition.row + 1;
    const docComment = getLeadingDocComment(lines, node.startPosition.row);
    const body = docComment ? `${docComment}\n${node.text}` : node.text;
    const signature = makeSignatureFromNode(node, docComment, language);
    const typeStub = makeTypeStubFromNode(node, kind, signature);
    const tokensFull = countTokens(body);
    const skeleton = makeSkeletonFromNode(body, language, tokensFull);
    const routes = extractRoutesFromText(node.text, routerPrefixes);
    const before = (lines[node.startPosition.row] ?? "").slice(0, node.startPosition.column).trim();

    out.push({
      id: `${filePath}::${qualifiedName}:${startLine}`,
      name,
      qualifiedName,
      kind,
      language,
      filePath,
      startLine,
      endLine,
      exported,
      ...(/^export(?:\s+default)?$/.test(before) ? { exportText: `${before} ` } : {}),
      docComment,
      body,
      skeleton,
      signature,
      typeStub,
      tokensFull,
      tokensSkeleton: countTokens(skeleton),
      tokensSig: countTokens(signature),
      tokensStub: countTokens(typeStub),
      referencedNames: collectReferencedNames(node, name),
      ...(routes.definedRoutes.length > 0
        ? { definedRoutes: routes.definedRoutes }
        : {}),
      ...(routes.calledRoutes.length > 0
        ? { calledRoutes: routes.calledRoutes }
        : {}),
    });
  }

  function walk(node: SyntaxNode, className?: string, parentExported = false): void {
    if (node.type === "export_statement") {
      for (const child of node.namedChildren) {
        walk(child, className, true);
      }
      return;
    }

    if (node.type === "function_declaration") {
      const nameNode = node.childForFieldName("name");
      if (nameNode) {
        const name = nameNode.text;
        pushSymbol(node, name, name, "function", parentExported);
      }
      return;
    }

    if (node.type === "class_declaration") {
      const nameNode = node.childForFieldName("name");
      const cname = nameNode?.text ?? "AnonymousClass";
      pushSymbol(node, cname, cname, "class", parentExported);

      const bodyNode = node.childForFieldName("body");
      if (bodyNode) {
        for (const member of bodyNode.namedChildren) {
          walk(member, cname, parentExported);
        }
      }
      return;
    }

    if (node.type === "method_definition" && className) {
      const nameNode = node.childForFieldName("name");
      if (nameNode) {
        const name = nameNode.text;
        if (name !== "constructor") {
          pushSymbol(
            node,
            name,
            `${className}.${name}`,
            "method",
            parentExported
          );
        }
      }
      return;
    }

    if (node.type === "interface_declaration") {
      const nameNode = node.childForFieldName("name");
      if (nameNode) {
        pushSymbol(node, nameNode.text, nameNode.text, "interface", parentExported);
      }
      return;
    }

    if (node.type === "type_alias_declaration") {
      const nameNode = node.childForFieldName("name");
      if (nameNode) {
        pushSymbol(node, nameNode.text, nameNode.text, "type", parentExported);
      }
      return;
    }

    if (node.type === "enum_declaration") {
      const nameNode = node.childForFieldName("name");
      if (nameNode) {
        pushSymbol(node, nameNode.text, nameNode.text, "enum", parentExported);
      }
      return;
    }

    if (
      node.type === "lexical_declaration" ||
      node.type === "variable_declaration"
    ) {
      for (const decl of node.namedChildren) {
        if (decl.type === "variable_declarator") {
          const nameNode = decl.childForFieldName("name");
          const valueNode = decl.childForFieldName("value");
          if (
            nameNode &&
            valueNode &&
            (valueNode.type === "arrow_function" ||
              valueNode.type === "function_expression")
          ) {
            pushSymbol(
              node,
              nameNode.text,
              nameNode.text,
              "function",
              parentExported
            );
          } else if (nameNode && valueNode && wrapsMultiLineFunction(valueNode)) {
            // const server = http.createServer((req, res) => {...}), memo(() => {...}), ...
            pushSymbol(
              node,
              nameNode.text,
              nameNode.text,
              "function",
              parentExported
            );
          }
        }
      }
      return;
    }

    if (node.type === "expression_statement") {
      // app.get("/api/orders", async (req, res) => {...}): the handler has no name of its own
      const route = inlineRouteName(node.namedChildren[0]);
      if (route) {
        pushSymbol(node, route, route, "function", false);
        return;
      }
    }

    for (const child of node.namedChildren) {
      walk(child, className, false);
    }
  }

  walk(root);
}

function extractPythonSymbols(
  root: SyntaxNode,
  filePath: string,
  lines: string[],
  out: SymbolNode[],
  routerPrefixes: Map<string, string>
): void {
  function pushSymbol(
    outerNode: SyntaxNode,
    sigNode: SyntaxNode,
    name: string,
    qualifiedName: string,
    kind: SymbolKind
  ): void {
    const startLine = outerNode.startPosition.row + 1;
    const endLine = outerNode.endPosition.row + 1;
    const docComment = getLeadingDocComment(lines, outerNode.startPosition.row);
    const body = docComment ? `${docComment}\n${outerNode.text}` : outerNode.text;
    const signature = makeSignatureFromNode(sigNode, docComment, "python");
    const typeStub = makeTypeStubFromNode(sigNode, kind, signature);
    const tokensFull = countTokens(body);
    const skeleton = makeSkeletonFromNode(body, "python", tokensFull);
    const routes = extractRoutesFromText(outerNode.text, routerPrefixes);

    out.push({
      id: `${filePath}::${qualifiedName}:${startLine}`,
      name,
      qualifiedName,
      kind,
      language: "python",
      filePath,
      startLine,
      endLine,
      exported: !name.startsWith("_"),
      docComment,
      body,
      skeleton,
      signature,
      typeStub,
      tokensFull,
      tokensSkeleton: countTokens(skeleton),
      tokensSig: countTokens(signature),
      tokensStub: countTokens(typeStub),
      referencedNames: collectReferencedNames(outerNode, name),
      ...(routes.definedRoutes.length > 0
        ? { definedRoutes: routes.definedRoutes }
        : {}),
      ...(routes.calledRoutes.length > 0
        ? { calledRoutes: routes.calledRoutes }
        : {}),
    });
  }

  function walk(node: SyntaxNode, className?: string): void {
    if (node.type === "decorated_definition") {
      const inner =
        node.childForFieldName("definition") ??
        node.namedChildren.find(
          (c) =>
            c.type === "function_definition" || c.type === "class_definition"
        );
      if (inner) {
        if (inner.type === "function_definition") {
          const nameNode = inner.childForFieldName("name");
          if (nameNode) {
            const name = nameNode.text;
            const qualified = className ? `${className}.${name}` : name;
            pushSymbol(
              node,
              inner,
              name,
              qualified,
              className ? "method" : "function"
            );
          }
          return;
        }
        if (inner.type === "class_definition") {
          const nameNode = inner.childForFieldName("name");
          const cname = nameNode?.text ?? "AnonymousClass";
          pushSymbol(node, inner, cname, cname, "class");
          const bodyNode = inner.childForFieldName("body");
          if (bodyNode) {
            for (const child of bodyNode.namedChildren) {
              walk(child, cname);
            }
          }
          return;
        }
      }
    }

    if (node.type === "function_definition") {
      const nameNode = node.childForFieldName("name");
      if (nameNode) {
        const name = nameNode.text;
        const qualified = className ? `${className}.${name}` : name;
        pushSymbol(
          node,
          node,
          name,
          qualified,
          className ? "method" : "function"
        );
      }
      return;
    }

    if (node.type === "class_definition") {
      const nameNode = node.childForFieldName("name");
      const cname = nameNode?.text ?? "AnonymousClass";
      pushSymbol(node, node, cname, cname, "class");
      const bodyNode = node.childForFieldName("body");
      if (bodyNode) {
        for (const child of bodyNode.namedChildren) {
          walk(child, cname);
        }
      }
      return;
    }

    for (const child of node.namedChildren) {
      walk(child, className);
    }
  }

  walk(root);
}
