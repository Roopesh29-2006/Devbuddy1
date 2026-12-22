import type Parser from "web-tree-sitter";
import { normalizeRoutePath } from "./routePath.js";
import type { SupportedLanguage, SymbolNode } from "./types.js";

/** One HTTP page and the symbol that answers it. */
export interface PageInfo {
  method: string;
  path: string;
  filePath: string;
  line: number;
  symbolId: string;
}

const VERB_CALL = /\.(get|post|put|patch|delete|route)\(\s*["'](\/[^"']*)["']([^\n]*)/gi;
const JAVA_MAPPING = /@(Get|Post|Put|Patch|Delete)Mapping\b(?:\s*\((?:\s*(?:value|path)\s*=)?\s*"([^"]*)")?/;

/** The [method, path as written] pairs in a symbol's source. */
function declared(symbol: SymbolNode): Array<[string, string]> {
  if (symbol.language === "java") {
    const m = JAVA_MAPPING.exec(symbol.body);
    return m ? [[m[1].toUpperCase(), m[2] ?? ""]] : [];
  }
  return Array.from(symbol.body.matchAll(VERB_CALL), ([, verb, route, rest]) => {
    // Flask: @app.route("/x", methods=["POST"]) answers GET unless it says otherwise.
    const method = verb.toLowerCase() === "route" ? /methods\s*=\s*\[\s*["'](\w+)/.exec(rest)?.[1] ?? "get" : verb;
    return [method.toUpperCase(), route];
  });
}

/** Pages declared in the indexed code. A mounted router's prefix is part of the path. */
export function listPages(symbols: Iterable<SymbolNode>): PageInfo[] {
  const pages = new Map<string, PageInfo>();
  for (const s of symbols) {
    if (!s.definedRoutes?.length || /(?:^|\/)(?:tests?|__tests__)\/|\.(?:test|spec)\.\w+$/.test(s.filePath)) continue;
    for (const [method, raw] of declared(s)) {
      // The graph keeps normalised routes (":param", lower case), with and without the mount prefix.
      const own = normalizeRoutePath(raw);
      const tail = own === "/" ? "" : own;
      const longest = s.definedRoutes
        .filter((d) => d === own || d.endsWith(tail))
        .sort((a, b) => b.length - a.length)[0];
      if (!longest) continue; // a client call such as axios.get("/x"), not a page
      const prefix = longest === own ? "" : longest.slice(0, longest.length - tail.length);
      const full = `${prefix}${raw}`.replace(/(?<=.)\/+$/, "") || "/";
      const key = `${method} ${full}`;
      const old = pages.get(key);
      // A handler is more precise than a function that registers several of them.
      if (old && old.symbolId !== s.id && s.kind !== "function") continue;
      pages.set(key, { method, path: full, filePath: s.filePath, line: s.startLine, symbolId: s.id });
    }
  }
  return Array.from(pages.values()).sort(
    (a, b) => a.path.localeCompare(b.path) || a.method.localeCompare(b.method)
  );
}

type Node = Parser.SyntaxNode;

const LOOPS = new Set([
  "for_statement",
  "for_in_statement",
  "enhanced_for_statement",
  "while_statement",
  "do_statement",
  "list_comprehension",
]);
const LOOP_METHODS = /^(?:map|forEach|flatMap|for_each)$/;
const READS_DATA = /^(?:find|fetch|load|query|select|execute|read|search|count|get\w|all$|one$|run$)/i;
const DATA_OWNER =
  /(?:db|database|repo|repository|dao|client|conn|connection|cursor|session|stmt|statement|pool|prisma|model|store|template|mapper)$/i;

function callee(call: Node): { owner: string; name: string } | null {
  if (call.type === "method_invocation") {
    return {
      owner: call.childForFieldName("object")?.text ?? "",
      name: call.childForFieldName("name")?.text ?? "",
    };
  }
  const fn = call.childForFieldName("function");
  if (!fn) return null;
  const at = fn.text.lastIndexOf(".");
  return { owner: at < 0 ? "" : fn.text.slice(0, at), name: fn.text.slice(at + 1) };
}

const isCall = (n: Node) =>
  n.type === "call_expression" || n.type === "call" || n.type === "method_invocation";

export interface LoopedCall {
  /** As written, like `db.findItemsByOrder`. */
  call: string;
  name: string;
  line: number;
}

/** Calls inside a loop that wait for something: awaited calls, and calls that read from a data source. */
export function loopedCalls(root: Node, language: SupportedLanguage): LoopedCall[] {
  const out: LoopedCall[] = [];
  const visit = (node: Node, inLoop: boolean) => {
    const loop = inLoop || LOOPS.has(node.type);
    if (isCall(node)) {
      const c = callee(node);
      if (c && inLoop) {
        const awaited =
          node.parent?.type === "await_expression" || (language === "python" && node.parent?.type === "await");
        const reads = READS_DATA.test(c.name) && DATA_OWNER.test(c.owner);
        if ((awaited && !/^Promise$/.test(c.owner)) || reads) {
          out.push({
            call: c.owner ? `${c.owner}.${c.name}` : c.name,
            name: c.name,
            line: node.startPosition.row + 1,
          });
        }
      }
      if (c && LOOP_METHODS.test(c.name)) {
        // Only the callback repeats, not the list it runs over.
        const args = node.childForFieldName("arguments");
        for (const child of node.namedChildren) visit(child, loop || child.id === args?.id);
        return;
      }
    }
    for (const child of node.namedChildren) visit(child, loop);
  };
  visit(root, false);
  const seen = new Set<string>();
  return out.filter((c) => {
    const key = `${c.line}:${c.call}`;
    return !seen.has(key) && Boolean(seen.add(key));
  });
}
