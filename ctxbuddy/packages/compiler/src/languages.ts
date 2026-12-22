import path from "node:path";
import v8 from "node:v8";
import type Parser from "web-tree-sitter";
import type { SupportedLanguage, SymbolKind } from "./types.js";

type Node = Parser.SyntaxNode;

// Node optimises a grammar after its first few parses, and until that is done (1 to 9 seconds)
// neither loading another grammar nor ending the process gets anywhere. With this it waits for heavy use.
v8.setFlagsFromString("--wasm-tiering-budget=1000000000");

export const GRAMMAR_FILES: Record<SupportedLanguage, string> = {
  typescript: "tree-sitter-typescript.wasm",
  tsx: "tree-sitter-tsx.wasm",
  javascript: "tree-sitter-javascript.wasm",
  python: "tree-sitter-python.wasm",
  java: "tree-sitter-java.wasm",
  go: "tree-sitter-go.wasm",
  rust: "tree-sitter-rust.wasm",
  csharp: "tree-sitter-c_sharp.wasm",
  php: "tree-sitter-php.wasm",
  ruby: "tree-sitter-ruby.wasm",
  kotlin: "tree-sitter-kotlin.wasm",
  swift: "tree-sitter-swift.wasm",
  c: "tree-sitter-c.wasm",
  cpp: "tree-sitter-cpp.wasm",
};

const EXT_TO_LANG: Record<string, SupportedLanguage> = {
  ".ts": "typescript",
  ".mts": "typescript",
  ".cts": "typescript",
  ".tsx": "tsx",
  ".js": "javascript",
  ".mjs": "javascript",
  ".cjs": "javascript",
  ".jsx": "javascript",
  ".py": "python",
  ".java": "java",
  ".go": "go",
  ".rs": "rust",
  ".cs": "csharp",
  ".php": "php",
  ".rb": "ruby",
  ".kt": "kotlin",
  ".kts": "kotlin",
  ".swift": "swift",
  ".c": "c",
  ".h": "cpp", // C headers parse as C++ too
  ".cpp": "cpp",
  ".cc": "cpp",
  ".cxx": "cpp",
  ".hpp": "cpp",
  ".hh": "cpp",
};

export function detectLanguage(filePath: string): SupportedLanguage | null {
  return EXT_TO_LANG[path.extname(filePath).toLowerCase()] ?? null;
}

/** In these, "#" starts a comment, or an attribute that belongs to the next declaration. */
export const HASH_COMMENTS: ReadonlySet<SupportedLanguage> = new Set(["python", "ruby", "php", "rust"]);

/** Files in one folder see each other without an import. */
export const SHARED_FOLDER: ReadonlySet<SupportedLanguage> = new Set(["go", "java", "kotlin", "csharp", "swift"]);

/**
 * Languages read with the rules in this file: which nodes declare something.
 * TypeScript, JavaScript, Python and Java have their own code in parser.ts.
 */
const DECLARATIONS: Partial<Record<SupportedLanguage, Record<string, SymbolKind>>> = {
  go: { function_declaration: "function", method_declaration: "method", type_spec: "type", type_alias: "type" },
  rust: {
    function_item: "function",
    struct_item: "class",
    enum_item: "enum",
    trait_item: "interface",
    type_item: "type",
    macro_definition: "function",
  },
  csharp: {
    class_declaration: "class",
    struct_declaration: "class",
    record_declaration: "class",
    record_struct_declaration: "class",
    interface_declaration: "interface",
    enum_declaration: "enum",
    method_declaration: "method",
    constructor_declaration: "method",
  },
  php: {
    function_definition: "function",
    class_declaration: "class",
    trait_declaration: "class",
    interface_declaration: "interface",
    enum_declaration: "enum",
    method_declaration: "method",
  },
  ruby: { class: "class", module: "class", method: "function", singleton_method: "function" },
  kotlin: { function_declaration: "function", class_declaration: "class", object_declaration: "class" },
  swift: { function_declaration: "function", class_declaration: "class", protocol_declaration: "interface" },
  c: { function_definition: "function", struct_specifier: "class", enum_specifier: "enum", type_definition: "type" },
  cpp: {
    function_definition: "function",
    class_specifier: "class",
    struct_specifier: "class",
    enum_specifier: "enum",
    type_definition: "type",
  },
};

export const hasRules = (language: SupportedLanguage): boolean => language in DECLARATIONS;

export interface Declaration {
  node: Node;
  name: string;
  qualifiedName: string;
  kind: SymbolKind;
  exported: boolean;
}

function nameNode(node: Node): Node | null {
  const named = node.childForFieldName("name");
  if (named) return named;
  // C and C++ wrap the name: `int *total(...)` is a pointer to a function called total.
  let d = node.childForFieldName("declarator");
  while (d) {
    const inner = d.childForFieldName("declarator") ?? (d.type === "reference_declarator" ? d.namedChildren[0] : null);
    if (!inner) return d;
    d = inner;
  }
  // Kotlin's grammar names no fields.
  return node.namedChildren.find((c) => c.type === "simple_identifier" || c.type === "type_identifier") ?? null;
}

const firstOf = (node: Node | null, type: string): string => node?.descendantsOfType(type)[0]?.text ?? "";

/** The text before the body, where modifiers and keywords are. */
const head = (node: Node): string => node.text.split("{", 1)[0];

function isExported(node: Node, name: string, language: SupportedLanguage): boolean {
  if (language === "go") return /^\p{Lu}/u.test(name);
  if (language === "rust") return node.namedChildren.some((c) => c.type === "visibility_modifier");
  if (language === "csharp") return /\bpublic\b/.test(head(node));
  return !/\b(?:private|fileprivate|static)\b/.test(head(node).split(name, 1)[0]);
}

/** Every function, method and type declared in the file, outermost first. */
export function findDeclarations(root: Node, language: SupportedLanguage): Declaration[] {
  const kinds = DECLARATIONS[language] ?? {};
  const out: Declaration[] = [];

  function walk(node: Node, owner: string): void {
    let kind: SymbolKind | undefined = kinds[node.type];
    // `struct cart *c` only mentions a type; with a body it declares one.
    if (/^(?:struct|enum|class)_specifier$/.test(node.type) && !node.childForFieldName("body")) kind = undefined;
    const found = kind ? nameNode(node) : null;
    if (!kind || !found) {
      // `impl Cart { ... }` holds methods of Cart, which is declared elsewhere.
      const inner = node.type === "impl_item" ? firstOf(node.childForFieldName("type"), "type_identifier") : owner;
      for (const child of node.namedChildren) walk(child, inner);
      return;
    }

    const parts = found.text.replace(/<.*>$/s, "").split("::");
    const name = parts.pop() as string;
    const outer = node.type === "method_declaration" && language === "go"
      ? firstOf(node.childForFieldName("receiver"), "type_identifier")
      : parts.pop() ?? owner;

    let shown = node;
    if (node.type === "type_spec") {
      const type = node.childForFieldName("type")?.type;
      if (type === "struct_type") kind = "class";
      if (type === "interface_type") kind = "interface";
      if (node.parent?.namedChildCount === 1) shown = node.parent; // include the word `type`
    } else if (node.type === "type_definition" && /^(?:struct|enum|union)_specifier$/.test(node.childForFieldName("type")?.type ?? "")) {
      kind = node.childForFieldName("type")?.type === "enum_specifier" ? "enum" : "class";
    } else if (node.type === "class_declaration" && (language === "kotlin" || language === "swift")) {
      if (/\binterface\s/.test(head(node))) kind = "interface";
      if (/\benum\s/.test(head(node))) kind = "enum";
    }
    if (kind === "function" && outer) kind = "method";

    const qualifiedName = outer ? `${outer}.${name}` : name;
    out.push({ node: shown, name, qualifiedName, kind, exported: isExported(node, name, language) });
    if (kind === "function" || kind === "method" || node.type === "type_definition") return;
    for (const child of node.namedChildren) walk(child, name);
  }

  walk(root, "");
  return out;
}

export function bodyNode(node: Node): Node | null {
  return node.childForFieldName("body") ?? node.namedChildren.find((c) => /^(?:function|class|enum_class)_body$/.test(c.type)) ?? null;
}

const CALL =
  /^(?:call|(?:function_|member_|nullsafe_member_|scoped_)?call_expression|invocation_expression|object_creation_expression)$/;
const RUBY_BARE_CALL = /^(?:body_statement|then|else|block_body|return|(?:if|unless)_modifier)$/;
/** Too common to say which one is meant. */
const EVERYWHERE = new Set(["new", "init", "default", "main", "from", "into", "clone", "to_string", "toString", "String", "Self", "Object"]);

/** Methods of built-in types. A call to one means the project's own only when that is in the same or an imported file. */
export const BUILT_IN = new Set(
  ("add all and any append apply args as_str bytes chars check clear close collect concat contains copy count create delete each " +
    "empty end equals exists expect extend filter find first flush format get get_mut has hash index insert is_empty iter join " +
    "keys last len length let lines load lock log map match max min name next none ok open parse path pop print push put read " +
    "remove replace reverse run save send set size skip sleep some sort split start starts_with status stop sum take text then " +
    "to_owned toArray toList trim unwrap update value values var with write").split(" ")
);

/** `add` for `money.add`, `Money::add<T>` or `money->add`. */
function lastName(node: Node): string {
  const parts = node.namedChildren.filter((c) => !/argument|type_param/.test(c.type));
  return parts.length > 0 ? lastName(parts[parts.length - 1]) : node.text;
}

/** Names of the functions that `node` calls and the types it mentions. */
export function usedNames(node: Node, ownName: string): string[] {
  const names = new Set<string>();
  function walk(n: Node): void {
    if (CALL.test(n.type)) {
      const called =
        n.childForFieldName("function") ?? n.childForFieldName("method") ?? n.childForFieldName("name") ??
        n.childForFieldName("type") ?? n.namedChildren[0];
      if (called) names.add(lastName(called));
    } else if (n.type === "type_identifier" || n.type === "constant") {
      names.add(n.text);
    } else if ((n.type === "identifier" || n.type === "name") && (/^\p{Lu}/u.test(n.text) || RUBY_BARE_CALL.test(n.parent?.type ?? ""))) {
      names.add(n.text);
    }
    for (const child of n.namedChildren) walk(child);
  }
  walk(node);
  return Array.from(names).filter((n) => n.length > 1 && n !== ownName && !EVERYWHERE.has(n) && /^\w+[?!]?$/.test(n));
}

/** What the file imports, as written. */
export function findImports(root: Node, language: SupportedLanguage): string[] {
  const types: Partial<Record<SupportedLanguage, string[]>> = {
    go: ["import_spec"],
    rust: ["use_declaration", "mod_item"],
    csharp: ["using_directive"],
    php: ["namespace_use_clause"],
    kotlin: ["import_header"],
    ruby: ["call"],
    c: ["preproc_include"],
    cpp: ["preproc_include"],
  };
  return root.descendantsOfType(types[language] ?? []).flatMap((n) => {
    if (n.type === "mod_item") return n.childForFieldName("body") ? [] : [n.childForFieldName("name")?.text ?? ""];
    if (n.type === "call" && !/^require(?:_relative)?$/.test(n.childForFieldName("method")?.text ?? "")) return [];
    if (n.type === "import_spec") return [n.childForFieldName("path")?.text.replace(/["`]/g, "") ?? ""];
    return [n.text.replace(/^\s*(?:pub(?:\([^)]*\))?\s+)?(?:global\s+)?(?:use|using|import|#\s*include|require(?:_relative)?)\s*/, "").replace(/["'<>();]/g, "").trim()];
  });
}

/** File or folder names that an import may stand for. */
export function moduleNames(specifier: string, language: SupportedLanguage): string[] {
  if (language === "c" || language === "cpp") return [path.posix.basename(specifier).replace(/\.\w+$/, "")];
  const words = specifier.replace(/\s+as\s+\w+/g, "").match(/[\w-]+/g) ?? [];
  if (language === "rust") return words.filter((w) => !/^(?:crate|self|super|std|core)$/.test(w));
  return words.slice(language === "kotlin" ? -2 : -1);
}
