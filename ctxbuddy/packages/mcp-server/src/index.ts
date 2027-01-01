#!/usr/bin/env node
import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { StdioServerTransport } from "@modelcontextprotocol/sdk/server/stdio.js";
import { ContextCompiler, type SymbolNode, withExport } from "@ctx-compile/compiler";
import { z } from "zod";
import {
  capFormattedPacket,
  defaultMaxChars,
} from "./packetCap.js";
import { registerCodeTools } from "./codeTools.js";
import { registerPerfTools } from "./perfTools.js";
import { registerCheckAppTools } from "./checkApp.js";
import { registerSecurityTools } from "./safebuddy/tools.js";

const compiler = new ContextCompiler({ diskCache: true });

const server = new McpServer({
  name: "ctx-compile",
  version: "0.1.0",
});

async function resolveSymbolForExpand(
  repoPath: string,
  query: { symbolId?: string; symbolName?: string; filePath?: string }
): Promise<{ target: string; symbol: SymbolNode | null }> {
  const target = query.symbolId?.trim() || query.symbolName?.trim() || "";
  if (!target) {
    return { target: "", symbol: null };
  }

  let sym = await compiler.expandSymbol(repoPath, target);
  if (
    sym &&
    query.filePath &&
    !sym.filePath.endsWith(query.filePath.replace(/\\/g, "/"))
  ) {
    const snap = await compiler.getGraphSnapshot(repoPath);
    const normFile = query.filePath.replace(/\\/g, "/");
    const matched = snap.nodes.find(
      (n) =>
        (n.name === target || n.id.includes(target)) &&
        n.filePath.endsWith(normFile)
    );
    if (matched) {
      sym = await compiler.expandSymbol(repoPath, matched.id);
    }
  }

  return { target, symbol: sym };
}

function formatExpandedSymbol(sym: SymbolNode): string {
  return `// [full] ${sym.filePath}:${sym.startLine}-${sym.endLine} ${sym.qualifiedName}\n${withExport(sym, sym.body)}`;
}

server.tool(
  "compile_context",
  "Get the code that matters for a task: the most relevant symbols in full, their neighbours as signatures. Call before reading or searching files.",
  {
    repoPath: z.string().describe("Absolute path to the repository root"),
    task: z.string().describe("Coding task, bug description, or feature prompt"),
    tokenBudget: z
      .number()
      .int()
      .min(500)
      .max(64000)
      .optional()
      .describe("Maximum token budget for the compiled packet (default: 4000)"),
    focusFiles: z
      .array(z.string())
      .optional()
      .describe("Optional relative file paths to prioritize"),
    focusSymbols: z
      .array(z.string())
      .optional()
      .describe("Optional symbol names to prioritize"),
    exclude: z
      .array(z.string())
      .optional()
      .describe("Symbols (ids or names) already shown in this chat; they are not sent again"),
    maxChars: z
      .number()
      .int()
      .min(1500)
      .max(40000)
      .optional()
      .describe(
        "Longest text to return, for clients that save long tool output to a file (default: enough for the token budget)"
      ),
  },
  async ({
    repoPath,
    task,
    tokenBudget,
    focusFiles,
    focusSymbols,
    exclude,
    maxChars,
  }) => {
    const result = await compiler.compile(repoPath, {
      task,
      tokenBudget,
      focusFiles,
      focusSymbols,
      excludeSymbols: exclude,
    });

    const capped = capFormattedPacket(
      result,
      maxChars ?? defaultMaxChars(tokenBudget)
    );

    return {
      content: [
        {
          type: "text",
          text: capped,
        },
      ],
    };
  }
);

server.tool(
  "expand_symbols",
  "Get the full source of 1 to 6 symbols in one call.",
  {
    repoPath: z.string().describe("Absolute path to the repository root"),
    symbols: z
      .array(
        z.object({
          symbolId: z
            .string()
            .optional()
            .describe("Symbol ID (from compile_context output) or symbol name"),
          symbolName: z
            .string()
            .optional()
            .describe("Optional symbol name alias when symbolId is omitted"),
          filePath: z
            .string()
            .optional()
            .describe("Optional relative file path hint when looking up by symbolName"),
        })
      )
      .min(1)
      .max(6)
      .describe("1 to 6 symbol descriptors to expand in one batch"),
  },
  async ({ repoPath, symbols }) => {
    const blocks: string[] = [];
    let foundCount = 0;

    for (const item of symbols) {
      const { target, symbol } = await resolveSymbolForExpand(repoPath, item);
      if (!target) {
        blocks.push("// [INVALID ENTRY] Missing symbolId and symbolName");
        continue;
      }
      if (!symbol) {
        blocks.push(`// [NOT FOUND] ${target}`);
        continue;
      }
      foundCount++;
      blocks.push(formatExpandedSymbol(symbol));
    }

    return {
      content: [
        {
          type: "text",
          text: blocks.join("\n\n"),
        },
      ],
      ...(foundCount === 0 ? { isError: true } : {}),
    };
  }
);

server.tool(
  "inspect_graph",
  "Inspect the codebase AST dependency graph, complexity score, and recommended model tier for a task.",
  {
    repoPath: z.string().describe("Absolute path to the repository root"),
    task: z
      .string()
      .optional()
      .describe("Optional task to compute PageRank complexity metrics"),
  },
  async ({ repoPath, task }) => {
    if (task) {
      const result = await compiler.compile(repoPath, {
        task,
        tokenBudget: 4000,
      });
      return {
        content: [
          {
            type: "text",
            text: JSON.stringify(
              {
                metrics: result.metrics,
                usedTokens: result.usedTokens,
                rawBaselineTokens: result.rawBaselineTokens,
                tokensSaved: result.tokensSaved,
                savingsPercent: result.savingsPercent,
                compileTimeMs: result.compileTimeMs,
                topItems: result.items.map((item) => ({
                  symbolId: item.symbolId,
                  name: item.name,
                  tier: item.tier,
                  score: item.score,
                  tokens: item.tokens,
                  reason: item.reason,
                })),
              },
              null,
              2
            ),
          },
        ],
      };
    }

    const snapshot = await compiler.getGraphSnapshot(repoPath);
    return {
      content: [
        {
          type: "text",
          text: JSON.stringify(
            {
              nodeCount: snapshot.nodes.length,
              edgeCount: snapshot.edges.length,
              sampleNodes: snapshot.nodes.slice(0, 20),
              sampleEdges: snapshot.edges.slice(0, 20),
            },
            null,
            2
          ),
        },
      ],
    };
  }
);

registerCodeTools(server, compiler);
registerSecurityTools(server, registerPerfTools(server, undefined, undefined, compiler), compiler);
registerCheckAppTools(server);

server.registerPrompt(
  "compile_for_task",
  {
    title: "Compile AST Context for Task",
    description:
      "Compile a minimal, multi-resolution AST context packet and inject it directly into your coding agent chat (zero copy-paste).",
    argsSchema: {
      repoPath: z.string().describe("Absolute path to the repository root"),
      task: z.string().describe("Coding task, bug description, or question"),
      tokenBudget: z
        .string()
        .optional()
        .describe("Optional token budget (default: 3000)"),
    },
  },
  async ({ repoPath, task, tokenBudget }) => {
    const budgetNum = tokenBudget ? Number(tokenBudget) || 3000 : 3000;
    const result = await compiler.compile(repoPath, {
      task,
      tokenBudget: Math.min(64000, Math.max(500, budgetNum)),
    });

    return {
      messages: [
        {
          role: "user",
          content: {
            type: "text",
            text: [
              `Task: ${task}`,
              "",
              "Use the compiled AST context below (batch-expand up to 6 summarized Tier 2/3 symbols in 1 call via expand_symbols if you need their full bodies):",
              "",
              result.formattedPacket,
            ].join("\n"),
          },
        },
      ],
    };
  }
);

async function main(): Promise<void> {
  const transport = new StdioServerTransport();
  await server.connect(transport);
}

main().catch((err) => {
  console.error("ctx-compile MCP server error:", err);
  process.exit(1);
});
