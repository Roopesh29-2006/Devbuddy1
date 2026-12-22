import type { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { routeStep, type ContextCompiler, type SymbolNode } from "@ctx-compile/compiler";
import { z } from "zod";

const MAX_REFERENCES = 30;

function text(body: string, isError = false) {
  return { content: [{ type: "text" as const, text: body }], ...(isError ? { isError } : {}) };
}

/** One line for a symbol: its declaration without comment, body or line breaks. */
function declaration(s: SymbolNode): string {
  const own = s.docComment ? s.signature.slice(s.docComment.length + 1) : s.signature;
  const flat = own
    .replace(/\s*\{ \/\* \.\.\. \*\/ \}$/, "")
    .replace(/\s+/g, " ")
    .trim();
  return flat.length > 160 ? `${flat.slice(0, 157)}...` : flat;
}

const repoPath = z.string().describe("Absolute path to the repository root");

export function registerCodeTools(server: McpServer, compiler: ContextCompiler): void {
  /** The one symbol meant by the caller, or a message that says why there is none. */
  async function pick(repo: string, symbol: string, file?: string): Promise<SymbolNode | string> {
    const found = await compiler.findSymbols(repo, symbol, file);
    if (found.length === 1) return found[0];
    if (found.length === 0) return `Symbol not found: ${symbol}`;
    const ids = found.slice(0, 10).map((s) => s.id);
    return `"${symbol}" matches ${found.length} symbols; pass one of these ids:\n${ids.join("\n")}`;
  }

  server.tool(
    "file_outline",
    "List a source file's symbols with line ranges, without their code. Use instead of reading the file to see its shape.",
    { repoPath, filePath: z.string() },
    async ({ repoPath, filePath }) => {
      const outline = await compiler.outlineFile(repoPath, filePath);
      if (!outline) return text(`Not an indexed source file: ${filePath}`, true);
      const lines = outline.symbols.map((s) => {
        const indent = s.kind === "method" ? "  " : "";
        return `${s.startLine}-${s.endLine} ${indent}${declaration(s)}`;
      });
      return text(
        `${outline.filePath} (${outline.rawTokens} tokens in full)\n${lines.join("\n") || "no named symbols"}`
      );
    }
  );

  server.tool(
    "find_symbol",
    "Find functions, classes, types and routes by part of their name. Returns file, lines and declaration.",
    { repoPath, query: z.string().min(2) },
    async ({ repoPath, query }) => {
      const found = await compiler.searchSymbols(repoPath, query);
      return text(
        found.map((s) => `${s.filePath}:${s.startLine}-${s.endLine} ${declaration(s)}`).join("\n") ||
          `No symbol with "${query}" in its name`
      );
    }
  );

  server.tool(
    "rename_symbol",
    "Rename a top-level function, class, type or constant in every file that uses it (JS, TS, Python). Refuses when a same-named thing makes it unsafe. Lists places it left alone, such as comments and text.",
    { repoPath, symbol: z.string().describe("Symbol id or name"), newName: z.string(), filePath: z.string().optional() },
    async ({ repoPath, symbol, newName, filePath }) => {
      const target = await pick(repoPath, symbol, filePath);
      if (typeof target === "string") return text(target, true);
      const r = await compiler.renameSymbol(repoPath, target, newName);
      if (!r.ok) return text(r.error, true);
      const places = r.changed.map((c) => `${c.filePath} (${c.places})`).join(", ");
      const left = r.notChanged.slice(0, MAX_REFERENCES).join(", ");
      return text(`Renamed ${target.name} to ${newName} in ${places}.${left ? ` Left alone, check: ${left}` : ""}`);
    }
  );

  server.tool(
    "find_references",
    "List the symbols that use a function, class, type or route, with the line where they do.",
    {
      repoPath,
      symbol: z.string().describe("Symbol id or name"),
      filePath: z.string().optional(),
    },
    async ({ repoPath, symbol, filePath }) => {
      const target = await pick(repoPath, symbol, filePath);
      if (typeof target === "string") return text(target, true);
      const refs = await compiler.findReferences(repoPath, target);
      const lines = refs
        .slice(0, MAX_REFERENCES)
        .map((r) => `${r.from.filePath}:${r.line} ${r.from.qualifiedName}: ${r.text}`);
      if (refs.length > MAX_REFERENCES) lines.push(`(${refs.length - MAX_REFERENCES} more)`);
      const at = `${target.filePath}:${target.startLine}-${target.endLine}`;
      return text(
        [
          `${target.qualifiedName} ${at}: ${refs.length} reference(s), matched by name and imports`,
          ...lines,
        ].join("\n")
      );
    }
  );

  server.tool(
    "edit_symbol",
    "Replace a whole function, method or class, insert code before/after it, or delete it, without quoting the old code. Refuses if the file would stop parsing, or to delete what is still used.",
    {
      repoPath,
      symbol: z.string().describe("Symbol id or name"),
      code: z
        .string()
        .min(1)
        .optional()
        .describe("New code, indented as in the file; the comment above the symbol is kept. Not for delete"),
      position: z
        .enum(["replace", "before", "after", "delete"])
        .optional()
        .describe("Default: replace"),
      filePath: z.string().optional(),
    },
    async ({ repoPath, symbol, code, position, filePath }) => {
      const target = await pick(repoPath, symbol, filePath);
      if (typeof target === "string") return text(target, true);
      if (position === "delete") {
        const deleted = await compiler.deleteSymbol(repoPath, target);
        return deleted.ok ? text(`Deleted ${target.qualifiedName} from ${target.filePath}`) : text(deleted.error, true);
      }
      if (!code) return text("code is needed", true);
      const result = await compiler.editSymbol(repoPath, target, code, position);
      return result.ok
        ? text(`Written: ${target.filePath}:${result.startLine}-${result.endLine}`)
        : text(result.error, true);
    }
  );

  server.tool(
    "route_step",
    "Get the model size, effort and subagent for one step of the task. Call it again with `failures` after a failed attempt to move up.",
    {
      repoPath,
      task: z.string().describe("What this step does"),
      step: z.enum(["read", "diagnose", "plan", "write", "check"]).optional(),
      failures: z.number().int().min(0).max(10).optional(),
    },
    async ({ repoPath, task, step, failures }) => {
      const packet = await compiler.compile(repoPath, { task, tokenBudget: 2000 });
      const complexity = packet.items.length > 0 ? packet.metrics.complexityScore : 0;
      const codeTokens = packet.rawBaselineTokens;
      return text(JSON.stringify(routeStep({ task, step, failures, complexity, codeTokens })));
    }
  );
}
