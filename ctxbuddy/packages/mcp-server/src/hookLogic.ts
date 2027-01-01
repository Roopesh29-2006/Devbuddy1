// This starts before and after every command, so each event loads only its own code.
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";

export interface HookInput {
  hook_event_name?: string;
  cwd?: string;
  permission_mode?: string;
  prompt?: string;
  tool_name?: string;
  tool_input?: Record<string, unknown>;
  tool_response?: unknown;
}

type HookOutput = { hookSpecificOutput: Record<string, unknown> } | null;

const HOOK_PATH = fileURLToPath(new URL("./hook.js", import.meta.url));
const MAX_HINT_SYMBOLS = 6;
/** DevBuddy's tools that need a person's yes. */
const CHECK_TOOL = /^mcp__.+__check_app/;
/** `devbuddy consistency check`, also with the jar: "y" could be piped into it. The mode note is the hook's alone. */
const STARTS_CHECK = /\bconsistency["'`]*\s+["'`]*(?:check|try)\b|claude-mode\.json|\bremembered\.json|[\\/]checks[\\/]check-(?:try|run)-/i;
const WRITES_FILE = /^(?:Write|Edit|MultiEdit|NotebookEdit)$/;

/** The user names a tool, or pastes a command: there is nothing left to route. */
const DIRECT_ORDER = new RegExp(
  [
    String.raw`\b(?:compile_context|expand_symbols|file_outline|find_references|find_symbol|edit_symbol|rename_symbol|route_step|diagnose tool|sustain tool|prove_fix|job_status|read_evidence)\b`,
    String.raw`^\s*(?:run|execute)?:?\s*[\x60$>]?\s*(?:node|npm|npx|pnpm|yarn|git|docker|python3?|pip|java|mvnw?|curl|cd|ls)\s+(?:-|"|\S*[./\\]\S|(?:run|test|start|build|install|ci|status|log|diff|add|commit|push|pull|checkout|clone|compose|ps)\b)`,
  ].join("|"),
  "i"
);

/** Builds the index of `repo` and saves it for the next prompt. */
export async function buildIndex(repo: string): Promise<void> {
  const { ContextCompiler } = await import("@ctx-compile/compiler");
  await new ContextCompiler({ diskCache: true }).indexRepo(repo);
}

async function promptHint(prompt: string, cwd: string): Promise<string | null> {
  if (/^\s*[/!#<]/.test(prompt) || prompt.trim().split(/\s+/).length < 4) return null;
  if (DIRECT_ORDER.test(prompt)) return null;
  const { ContextCompiler, hasDiskIndex, queryWords } = await import("@ctx-compile/compiler");
  if (!(await hasDiskIndex(cwd))) {
    // The first index takes seconds; build it in the background instead of delaying the prompt.
    const { spawn } = await import("node:child_process");
    spawn(process.execPath, [HOOK_PATH, "--index", path.resolve(cwd)], {
      cwd: os.homedir(), // a process locks its folder on Windows
      detached: true,
      stdio: "ignore",
      windowsHide: true,
    }).unref();
    return null;
  }
  const result = await new ContextCompiler({ diskCache: true }).compile(cwd, {
    task: prompt.slice(0, 1500),
    tokenBudget: 1500,
  });
  // One shared word is chance: an empty project, or a prompt that is not about this code.
  const enough = Math.min(2, queryWords(prompt).size / 5);
  if (!result.items.some((i) => i.named || (i.matched?.length && i.matched.length >= enough))) return null;
  const relevant = result.items.slice(0, MAX_HINT_SYMBOLS);

  const { routeStep } = await import("@ctx-compile/compiler/steps");
  const route = routeStep({
    task: prompt,
    complexity: result.metrics.complexityScore,
    codeTokens: result.rawBaselineTokens,
  });
  const where = route.agent
    ? `${route.tier === "mid" ? "this chat's" : route.tier} model${route.effort === "medium" ? "" : `, ${route.effort} effort`} (subagent ${route.agent})`
    : "small job, stay in this chat";
  return [
    `CTXbuddy: ${route.step} step -> ${where}.`,
    `Likely code: ${relevant.map((i) => `${i.filePath}:${i.startLine} ${i.name}`).join("; ")}.`,
    "compile_context gives their code in one call. Read any file it leaves out, and always read what you will change.",
  ].join("\n");
}

const deny = (why: string): HookOutput => ({
  hookSpecificOutput: { hookEventName: "PreToolUse", permissionDecision: "deny", permissionDecisionReason: why },
});

export async function handleHook(input: HookInput): Promise<HookOutput> {
  const event = input.hook_event_name;
  const cwd = input.cwd ?? process.cwd();

  if (event === "UserPromptSubmit") {
    const hint = await promptHint(input.prompt ?? "", cwd);
    return hint
      ? { hookSpecificOutput: { hookEventName: event, additionalContext: hint } }
      : null;
  }

  if (event === "PreToolUse" && CHECK_TOOL.test(input.tool_name ?? "")) {
    const { noteMode } = await import("./askPerson.js");
    // An empty mode is not the normal one: then nobody knows whether a person is asked.
    noteMode(input.permission_mode ?? "unknown");
    return null;
  }

  if (event === "PreToolUse" && WRITES_FILE.test(input.tool_name ?? "")) {
    const file = input.tool_input?.file_path ?? input.tool_input?.notebook_path;
    if (typeof file !== "string") return null;
    const { keptFile } = await import("./askPerson.js");
    return keptFile(path.resolve(cwd, file)) ? deny("This file belongs to DevBuddy's question to the person, so Claude can't change it.") : null;
  }

  const command = input.tool_input?.command;
  if (typeof command !== "string") return null;

  if (event === "PreToolUse") {
    if (STARTS_CHECK.test(command)) {
      return deny(
        "A check of the app needs a yes in the question window, so it can't be started, and its files can't be changed, from here. Use DevBuddy's check_app tools, or let the person run this command in their own terminal."
      );
    }
    if (input.tool_input?.run_in_background) return null;
    const [{ ownFilters }, { wrapCommand }] = await Promise.all([import("./filters.js"), import("./wrapScript.js")]);
    const wrapped = wrapCommand(command, input.tool_name, await ownFilters(cwd).catch(() => []));
    // No permissionDecision: the user's own permission rules still apply to the new command.
    return wrapped
      ? {
          hookSpecificOutput: {
            hookEventName: event,
            updatedInput: { ...input.tool_input, command: wrapped },
          },
        }
      : null;
  }

  if (event === "PostToolUse") {
    const response = input.tool_response as Record<string, unknown> | null;
    if (!response || typeof response !== "object") return null;
    if (typeof response.stdout !== "string" || response.persistedOutputPath) return null;
    const { shrinkOutput } = await import("./shrink.js");
    const short = await shrinkOutput(command, response.stdout, cwd);
    return short
      ? {
          hookSpecificOutput: {
            hookEventName: event,
            updatedToolOutput: { ...response, stdout: short },
          },
        }
      : null;
  }
  return null;
}
