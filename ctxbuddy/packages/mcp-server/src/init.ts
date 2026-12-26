import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";

export type SingleInitTarget = "antigravity" | "claude" | "cursor";
export type InitTarget = SingleInitTarget | "all";

export interface InitOptions {
  target?: InitTarget;
  dryRun?: boolean;
  configPath?: string;
  /** Optional repo root path to install `.agents/rules/ctx-compile.md`. */
  installRuleRepoPath?: string;
  /** Optional override for home directory (primarily for isolated tests). */
  homeDir?: string;
}

export interface RuleInstallResult {
  rulePath: string;
  geminiMdPath: string;
  action: "created" | "updated" | "would_create" | "would_update";
}

export interface McpServerEntry {
  command: string;
  args: string[];
}

export interface InitTargetResult {
  target: string;
  configPath: string;
  existed: boolean;
  action: "created" | "updated" | "would_create" | "would_update";
  backupPath: string | null;
  mcpEntry: McpServerEntry;
}

export interface InitSummary {
  mcpServerDistPath: string;
  dryRun: boolean;
  results: InitTargetResult[];
  ruleResult?: RuleInstallResult;
}

const RULE_BODY = `# CTX//COMPILE — Always-On AST Context Rule

Before running directory listings (\`Get-ChildItem\`), broad \`grep\`/\`Select-String\` searches, or reading multiple raw files to understand a task:
1. **FIRST**, call the \`ctx-compile\` MCP tool \`compile_context\` (via \`call_mcp_tool\` with \`ServerName: "ctx-compile"\`, \`ToolName: "compile_context"\`, and \`Arguments: { repoPath: "<workspace root>", task: "<concise task>", tokenBudget: 2200, maxChars: 7200 }\`).
2. Read the returned inline multi-resolution AST packet (Full Body, Smart Skeleton, Signatures, Type Stubs).
3. Answer directly from the compiled packet when sufficient; if multiple summarized Tier 2/3 or omitted symbols need their full bodies, batch up to 6 expansions in a single round-trip via \`expand_symbols\` (via \`call_mcp_tool\` with \`ServerName: "ctx-compile"\`, \`ToolName: "expand_symbols"\`) instead of calling \`read_file\` repeatedly.`;

export const AGENT_RULE_CONTENT = `---
trigger: always_on
description: Use ctx-compile MCP compile_context first to reduce token waste and latency before exploring files manually.
---

${RULE_BODY}
`;

const GEMINI_START_MARKER = "<!-- ctx-compile:start -->";
const GEMINI_END_MARKER = "<!-- ctx-compile:end -->";

function mergeGeminiMdBlock(existing: string): string {
  const block = `${GEMINI_START_MARKER}\n${RULE_BODY}\n${GEMINI_END_MARKER}`;
  const startIdx = existing.indexOf(GEMINI_START_MARKER);
  const endIdx = existing.indexOf(GEMINI_END_MARKER);
  if (startIdx !== -1 && endIdx !== -1 && endIdx > startIdx) {
    const before = existing.slice(0, startIdx).trimEnd();
    const after = existing.slice(endIdx + GEMINI_END_MARKER.length).trimStart();
    return [before, block, after].filter(Boolean).join("\n\n") + "\n";
  }
  const trimmed = existing.trimEnd();
  return trimmed ? `${trimmed}\n\n${block}\n` : `${block}\n`;
}

export async function installAgentRule(
  repoPath: string,
  dryRun = false
): Promise<RuleInstallResult> {
  const absRepo = path.resolve(repoPath);
  const rulePath = path.join(absRepo, ".agents", "rules", "ctx-compile.md");
  const geminiMdPath = path.join(absRepo, "GEMINI.md");
  let existed = false;
  try {
    await fs.stat(rulePath);
    existed = true;
  } catch {
    existed = false;
  }

  if (dryRun) {
    return {
      rulePath,
      geminiMdPath,
      action: existed ? "would_update" : "would_create",
    };
  }

  await fs.mkdir(path.dirname(rulePath), { recursive: true });
  await fs.writeFile(rulePath, AGENT_RULE_CONTENT, "utf-8");

  let existingGemini = "";
  try {
    existingGemini = await fs.readFile(geminiMdPath, "utf-8");
  } catch {
    existingGemini = "";
  }
  await fs.writeFile(geminiMdPath, mergeGeminiMdBlock(existingGemini), "utf-8");

  return {
    rulePath,
    geminiMdPath,
    action: existed ? "updated" : "created",
  };
}

const VALID_TARGETS: ReadonlySet<string> = new Set([
  "antigravity",
  "claude",
  "cursor",
  "all",
]);

export function isValidInitTarget(value: string): value is InitTarget {
  return VALID_TARGETS.has(value);
}

/**
 * Resolves the exact absolute path to packages/mcp-server/dist/index.js,
 * normalized with forward slashes for cross-platform JSON safety.
 */
export function resolveMcpServerDistPath(): string {
  const currentFile = fileURLToPath(import.meta.url);
  const currentDir = path.dirname(currentFile);
  const distPath =
    path.basename(currentDir) === "src"
      ? path.resolve(currentDir, "..", "dist", "index.js")
      : path.resolve(currentDir, "index.js");
  return distPath.replace(/\\/g, "/");
}

/**
 * Returns default MCP configuration paths for supported coding agents.
 */
export function getDefaultConfigPaths(
  homeDir = os.homedir()
): Record<SingleInitTarget, string> {
  return {
    antigravity: path.join(homeDir, ".gemini", "config", "mcp_config.json"),
    cursor: path.join(homeDir, ".cursor", "mcp.json"),
    claude: path.join(homeDir, ".claude.json"),
  };
}

function isPlainObject(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

async function applyToConfigFile(
  targetLabel: string,
  configPath: string,
  mcpEntry: McpServerEntry,
  dryRun: boolean
): Promise<InitTargetResult> {
  const absConfigPath = path.resolve(configPath);
  let existed = false;
  let existingData: Record<string, unknown> = {};

  try {
    const raw = await fs.readFile(absConfigPath, "utf-8");
    existed = true;
    const trimmed = raw.trim();
    if (trimmed.length > 0) {
      let parsed: unknown;
      try {
        parsed = JSON.parse(trimmed);
      } catch (err) {
        const msg = err instanceof Error ? err.message : String(err);
        throw new Error(
          `Cannot update ${absConfigPath}: file contains malformed JSON (${msg}). Fix the file manually before running ctx-compile init.`
        );
      }
      if (!isPlainObject(parsed)) {
        throw new Error(
          `Cannot update ${absConfigPath}: root JSON value must be an object.`
        );
      }
      existingData = parsed;
    }
  } catch (err) {
    const code = (err as NodeJS.ErrnoException)?.code;
    if (code !== "ENOENT") {
      throw err;
    }
  }

  const existingServers = existingData.mcpServers;
  if (existingServers !== undefined && !isPlainObject(existingServers)) {
    throw new Error(
      `Cannot update ${absConfigPath}: existing "mcpServers" field is not a JSON object.`
    );
  }

  const merged: Record<string, unknown> = {
    ...existingData,
    mcpServers: {
      ...(existingServers ?? {}),
      "ctx-compile": mcpEntry,
    },
  };

  if (dryRun) {
    return {
      target: targetLabel,
      configPath: absConfigPath,
      existed,
      action: existed ? "would_update" : "would_create",
      backupPath: null,
      mcpEntry,
    };
  }

  await fs.mkdir(path.dirname(absConfigPath), { recursive: true });

  let backupPath: string | null = null;
  if (existed) {
    backupPath = `${absConfigPath}.bak`;
    await fs.copyFile(absConfigPath, backupPath);
  }

  await fs.writeFile(
    absConfigPath,
    `${JSON.stringify(merged, null, 2)}\n`,
    "utf-8"
  );

  return {
    target: targetLabel,
    configPath: absConfigPath,
    existed,
    action: existed ? "updated" : "created",
    backupPath,
    mcpEntry,
  };
}

/**
 * Installs or updates the `ctx-compile` MCP server configuration for one or more
 * AI coding agent clients without touching existing server entries.
 */
export async function runInit(options: InitOptions = {}): Promise<InitSummary> {
  const dryRun = Boolean(options.dryRun);
  const mcpServerDistPath = resolveMcpServerDistPath();
  const mcpEntry: McpServerEntry = {
    command: "node",
    args: [mcpServerDistPath],
  };

  const results: InitTargetResult[] = [];

  if (options.configPath) {
    const label = options.target ?? "custom";
    results.push(
      await applyToConfigFile(label, options.configPath, mcpEntry, dryRun)
    );
    return { mcpServerDistPath, dryRun, results };
  }

  const target = options.target ?? "all";
  if (!isValidInitTarget(target)) {
    throw new Error(
      `Invalid target "${String(target)}". Expected one of: antigravity, claude, cursor, all.`
    );
  }

  const defaultPaths = getDefaultConfigPaths(options.homeDir);
  const targetsToApply: SingleInitTarget[] =
    target === "all" ? ["antigravity", "cursor", "claude"] : [target];

  for (const singleTarget of targetsToApply) {
    results.push(
      await applyToConfigFile(
        singleTarget,
        defaultPaths[singleTarget],
        mcpEntry,
        dryRun
      )
    );
  }

  const ruleResult = options.installRuleRepoPath
    ? await installAgentRule(options.installRuleRepoPath, dryRun)
    : undefined;

  return { mcpServerDistPath, dryRun, results, ...(ruleResult ? { ruleResult } : {}) };
}
