import type Parser from "web-tree-sitter";
import type { SupportedLanguage } from "./types.js";

type Node = Parser.SyntaxNode;

export interface FileRename {
  /** Character ranges to replace, in source order. */
  edits: Array<{ start: number; end: number; text: string }>;
  /** Why the rename is not safe in this file. */
  conflict?: string;
}

const NAME_NODES = new Set([
  "identifier",
  "type_identifier",
  "property_identifier",
  "shorthand_property_identifier",
  "shorthand_property_identifier_pattern",
]);
const PARAMETERS = new Set([
  "formal_parameters",
  "required_parameter",
  "optional_parameter",
  "rest_pattern",
  "array_pattern",
  "assignment_pattern",
  "catch_clause",
  "for_in_statement",
  "parameters",
  "lambda_parameters",
  "default_parameter",
  "typed_parameter",
  "typed_default_parameter",
  "for_in_clause",
]);
const DECLARATIONS =
  /^(?:function_declaration|generator_function_declaration|function_expression|class_declaration|class|type_alias_declaration|interface_declaration|enum_declaration|function_definition|class_definition)$/;

const isExports = (n: Node | null) => n?.text === "module.exports" || n?.text === "exports";
const same = (a: Node | null | undefined, b: Node | null | undefined) => Boolean(a && b && a.id === b.id);

/** The value a destructuring pattern takes its names from. */
function patternSource(node: Node): Node | null {
  let n: Node | null = node;
  while (n && n.type !== "variable_declarator" && n.type !== "assignment_expression") {
    if (/^(?:formal_parameters|required_parameter|statement_block)$/.test(n.type)) return null;
    n = n.parent;
  }
  return n?.childForFieldName("value") ?? n?.childForFieldName("right") ?? null;
}

const isImported = (value: Node | null) => Boolean(value && /^(?:await\s+import|require)\s*\(\s*["'`]\./.test(value.text));

/** True for `module.exports = { ... }`. */
function isExportObject(object: Node | null): boolean {
  const assignment = object?.parent;
  return assignment?.type === "assignment_expression" && isExports(assignment.childForFieldName("left"));
}

/**
 * Finds what has to change in one file when a top-level function, class, type or constant is
 * renamed. Works on names and syntax, not on types, so anything that could be a different thing
 * with the same name is a conflict or stays as it is.
 */
export function planFileRename(
  root: Node,
  language: SupportedLanguage,
  name: string,
  newName: string,
  options: { definitionLine: number | null; modules: Set<string> }
): FileRename {
  const edits: FileRename["edits"] = [];
  let conflict: string | undefined;
  const line = (n: Node) => n.startPosition.row + 1;
  const fail = (n: Node, why: string) => {
    conflict ??= `line ${line(n)}: ${why}`;
  };
  const replace = (n: Node, text = newName) => edits.push({ start: n.startIndex, end: n.endIndex, text });

  const visit = (n: Node) => {
    if (NAME_NODES.has(n.type) && n.text === newName) fail(n, `"${newName}" is already used`);
    if (NAME_NODES.has(n.type) && n.text === name) check(n);
    for (const c of n.namedChildren) visit(c);
  };

  const check = (n: Node) => {
    const parent = n.parent as Node;
    if (n.type === "shorthand_property_identifier") {
      return replace(n, isExportObject(parent) ? newName : `${name}: ${newName}`);
    }
    if (n.type === "shorthand_property_identifier_pattern") {
      return isImported(patternSource(n)) ? replace(n) : fail(n, `a local variable is also called "${name}"`);
    }
    const attribute = language === "python" && parent.type === "attribute" && same(parent.childForFieldName("attribute"), n);
    if (n.type === "property_identifier" || attribute) {
      if (parent.type === "pair" && same(parent.childForFieldName("key"), n)) {
        return isExportObject(parent.parent) ? replace(n) : undefined; // a key of some other object
      }
      if (parent.type === "pair_pattern") return isImported(patternSource(n)) ? replace(n) : undefined;
      const object = parent.childForFieldName("object");
      if (isExports(object) || (object && options.modules.has(object.text))) replace(n);
      return; // otherwise a method or field of something else
    }
    if (language === "python" && parent.type === "keyword_argument" && same(parent.childForFieldName("name"), n)) return;
    const declared =
      (parent.type === "variable_declarator" && same(parent.childForFieldName("name"), n) && !isImported(parent.childForFieldName("value"))) ||
      (parent.type === "assignment" && same(parent.childForFieldName("left"), n)) ||
      (DECLARATIONS.test(parent.type) && same(parent.childForFieldName("name"), n));
    if (declared && line(n) !== options.definitionLine) return fail(n, `another "${name}" is declared here`);
    const parameter =
      (PARAMETERS.has(parent.type) && !same(parent.childForFieldName("value") ?? parent.childForFieldName("right"), n)) ||
      (parent.type === "arrow_function" && same(parent.childForFieldName("parameter"), n));
    if (parameter) return fail(n, `a parameter or loop variable is also called "${name}"`);
    replace(n);
  };

  visit(root);
  return { edits: edits.sort((a, b) => a.start - b.start), ...(conflict ? { conflict } : {}) };
}

export function applyEdits(source: string, edits: FileRename["edits"]): string {
  let out = "";
  let at = 0;
  for (const e of edits) {
    out += source.slice(at, e.start) + e.text;
    at = e.end;
  }
  return out + source.slice(at);
}

export interface RenameResult {
  changed: Array<{ filePath: string; places: number }>;
  /** `file:line` of same-named members and text that were left as they are. */
  notChanged: string[];
}
