import type Parser from "web-tree-sitter";
import type { PageInfo } from "./pages.js";
import type { SupportedLanguage } from "./types.js";

type Node = Parser.SyntaxNode;

/** What a file says about who may reach its pages. */
export interface FileGuards {
  /** Names written between a page's path and its handler, or on a Python handler; by line of the page. */
  routes: Array<{ line: number; owner: string; guards: string[] }>;
  /** `router.use(requireLogin)`, `app.use("/admin", requireAdmin, adminRouter)`, `APIRouter(dependencies=[...])`. */
  uses: Array<{ line: number; owner: string; prefix: string; guards: string[]; mounts: boolean }>;
}

const VERBS = /^(?:get|post|put|patch|delete|all)$/;
/** Middleware that has nothing to do with who is asking. */
const NOT_A_GUARD =
  /^(?:express|cors|helmet|morgan|compression|bodyParser|cookieParser|multer|upload|serveStatic|logger|json|urlencoded|static|csrf|rateLimit|cache)\b|(?:Router|Routes|routes|router)$/;

/** `requireRole("admin")` keeps its argument: that is where the role is. */
function guardName(node: Node): string | null {
  if (node.type === "identifier" || node.type === "member_expression" || node.type === "attribute") return node.text;
  if (node.type === "call_expression" || node.type === "call") {
    const text = node.text.replace(/\s+/g, " ");
    return text.length <= 80 ? text : (node.childForFieldName("function")?.text ?? null);
  }
  return null;
}

const guardNames = (nodes: Node[]): string[] =>
  nodes
    .flatMap((n) => (n.type === "array" ? n.namedChildren : [n]))
    .flatMap((n) => guardName(n) ?? [])
    .filter((n) => !NOT_A_GUARD.test(n));

const quoted = (n: Node | undefined): string | null =>
  n?.type === "string" ? n.text.replace(/^[a-z]*["'`]|["'`]$/gi, "") : null;

function readScript(root: Node): FileGuards {
  const out: FileGuards = { routes: [], uses: [] };
  const visit = (node: Node) => {
    if (node.type === "call_expression") {
      const fn = node.childForFieldName("function");
      const args = node.childForFieldName("arguments")?.namedChildren.filter((a) => a.type !== "comment") ?? [];
      if (fn?.type === "member_expression" && args.length > 0) {
        const owner = fn.childForFieldName("object")?.text ?? "";
        const verb = fn.childForFieldName("property")?.text ?? "";
        const path = quoted(args[0]);
        const line = node.startPosition.row + 1;
        if (VERBS.test(verb) && path?.startsWith("/") && args.length > 1) {
          out.routes.push({ line, owner, guards: guardNames(args.slice(1, -1)) });
        } else if (verb === "use") {
          const rest = path === null ? args : args.slice(1);
          // The last argument of a use with a path is what gets mounted there.
          const mounts = path !== null && rest.length > 0;
          out.uses.push({ line, owner, prefix: path ?? "", guards: guardNames(mounts ? rest.slice(0, -1) : rest), mounts });
        }
      }
    }
    node.namedChildren.forEach(visit);
  };
  visit(root);
  return out;
}

const DEPENDS = /\b(?:Depends|Security)\(\s*([\w.]+(?:\([^()]*\))?)/g;

function readPython(root: Node): FileGuards {
  const out: FileGuards = { routes: [], uses: [] };
  const visit = (node: Node) => {
    if (node.type === "decorated_definition") {
      const decorators = node.namedChildren.filter((c) => c.type === "decorator").map((d) => d.text.slice(1).trim());
      const route = decorators.find((d) => /^\w[\w.]*\.(?:route|get|post|put|patch|delete)\(/.test(d));
      if (route) {
        const params = node.childForFieldName("definition")?.childForFieldName("parameters")?.text ?? "";
        const guards = [
          ...decorators.filter((d) => d !== route && !/\.(?:route|get|post|put|patch|delete)\(/.test(d)),
          ...Array.from(`${params} ${route}`.matchAll(DEPENDS), (m) => m[1]),
        ];
        out.routes.push({ line: node.startPosition.row + 1, owner: route.split(".")[0], guards });
      }
    }
    if (node.type === "assignment") {
      const right = node.childForFieldName("right")?.text ?? "";
      if (/^(?:fastapi\.)?(?:APIRouter|FastAPI)\(/.test(right)) {
        const guards = Array.from(right.matchAll(DEPENDS), (m) => m[1]);
        const owner = node.childForFieldName("left")?.text ?? "";
        if (guards.length > 0) out.uses.push({ line: node.startPosition.row + 1, owner, prefix: "", guards, mounts: false });
      }
    }
    node.namedChildren.forEach(visit);
  };
  visit(root);
  return out;
}

export function readGuards(root: Node, language: SupportedLanguage): FileGuards {
  if (language === "python") return readPython(root);
  return language === "typescript" || language === "tsx" || language === "javascript"
    ? readScript(root)
    : { routes: [], uses: [] };
}

const under = (path: string, prefix: string) => path === prefix || path.startsWith(`${prefix.replace(/\/$/, "")}/`);

/** The guards on each page: its own, its router's, and those of the place the router is mounted. */
export function guardsOf(page: PageInfo, files: Map<string, FileGuards>): string[] {
  const own = files.get(page.filePath);
  const route = own?.routes.find((r) => r.line === page.line);
  const found: string[] = [];
  for (const [file, { uses }] of files) {
    if (file === page.filePath) {
      const before = uses.filter((u) => u.line < page.line && !u.mounts && (!route || u.owner === route.owner));
      found.push(...before.filter((u) => !u.prefix || under(page.path, u.prefix)).flatMap((u) => u.guards));
      continue;
    }
    const mount = uses.find((u) => u.mounts && u.prefix !== "/" && under(page.path, u.prefix));
    if (!mount) continue;
    const before = uses.filter((u) => u.line < mount.line && !u.mounts && u.owner === mount.owner && !u.prefix);
    found.push(...before.flatMap((u) => u.guards), ...mount.guards);
  }
  return [...new Set([...found, ...(route?.guards ?? [])])];
}
