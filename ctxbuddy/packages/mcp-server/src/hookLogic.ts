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
  session_id?: string;
  /** Only inside a helper agent. */
  agent_id?: string;
  /** Why the chat started: startup, resume, clear, compact or fork. */
  source?: string;
}

type HookOutput = { hookSpecificOutput: Record<string, unknown> } | null;

const HOOK_PATH = fileURLToPath(new URL("./hook.js", import.meta.url));
const MAX_HINT_SYMBOLS = 6;
/** DevBuddy's tools that need a person's yes. */
const CHECK_TOOL = /^mcp__.+__check_app/;
/** `devbuddy consistency check`, also with the jar: "y" could be piped into it. The mode note is the hook's alone. */
const STARTS_CHECK = /\bconsistency["'`]*\s+["'`]*(?:check|try)\b|claude-mode\.json|\bremembered\.json|[\\/]checks[\\/]check-(?:try|run)-/i;
const WRITES_FILE = /^(?:Write|Edit|MultiEdit|NotebookEdit)$/;
/** The path in front of a match; the code after it keeps its backslashes. */
const MATCHED_PATH = /^(?:[A-Za-z]:)?[^:\n]+(?=[:-]\d+[:-])/gm;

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

  // First of all, before anything can return: what must not happen without the person.
  if (event === "PreToolUse") {
    const tool = input.tool_name ?? "";
    if (CHECK_TOOL.test(tool)) {
      const { noteMode } = await import("./askPerson.js");
      // An empty mode is not the normal one: then nobody knows whether a person is asked.
      noteMode(input.permission_mode ?? "unknown");
      return null;
    }
    if (WRITES_FILE.test(tool)) {
      const file = input.tool_input?.file_path ?? input.tool_input?.notebook_path;
      if (typeof file !== "string") return null;
      const { keptFile } = await import("./askPerson.js");
      return keptFile(path.resolve(cwd, file)) ? deny("This file belongs to DevBuddy's question to the person, so Claude can't change it.") : null;
    }
    const command = input.tool_input?.command;
    if (typeof command === "string" && STARTS_CHECK.test(command)) {
      return deny(
        "A check of the app needs a yes in the question window, so it can't be started, and its files can't be changed, from here. Use DevBuddy's check_app tools, or let the person run this command in their own terminal."
      );
    }
  }

  if (event === "UserPromptSubmit") {
    const hint = await promptHint(input.prompt ?? "", cwd);
    return hint
      ? { hookSpecificOutput: { hookEventName: event, additionalContext: hint } }
      : null;
  }

  if (event === "SessionStart") {
    if (input.session_id && (input.source === "compact" || input.source === "clear")) {
      const { forgetChat } = await import("./chatMemory.js");
      await forgetChat(input.session_id);
    }
    return null;
  }

  if (event === "PostToolUse") return afterTool(input, cwd);

  const command = input.tool_input?.command;
  if (event === "PreToolUse" && typeof command === "string") {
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
  return null;
}

/** The answer of a tool, in the same shape as Claude Code gave it, with less in it. */
async function afterTool(input: HookInput, cwd: string): Promise<HookOutput> {
  const tool = input.tool_name ?? "";
  // What was not tested, not watched or hidden must reach the person: nothing of it is left out.
  if (CHECK_TOOL.test(tool)) return null;
  const response = input.tool_response as Record<string, unknown> | unknown[] | null;
  if (!response || typeof response !== "object") return null;
  const { shrinkFile, shrinkResult } = await import("./shrink.js");
  const call = { tool, input: input.tool_input ?? {}, cwd, session: input.session_id, agent: input.agent_id };
  const answer = (updatedToolOutput: unknown, additionalContext?: string): HookOutput => ({
    hookSpecificOutput: { hookEventName: "PostToolUse", updatedToolOutput, ...(additionalContext ? { additionalContext } : {}) },
  });

  // A connector: a list of blocks, of which only a single text is touched.
  if (Array.isArray(response)) {
    const only = response.length === 1 ? (response[0] as { type?: string; text?: unknown }) : null;
    if (only?.type !== "text" || typeof only.text !== "string") return null;
    const text = await shrinkResult(call, only.text);
    return text === null ? null : answer([{ ...only, text }]);
  }
  if (tool === "Read") {
    const file = response.file as { filePath?: string; content?: unknown; startLine?: number; numLines?: number } | undefined;
    if (response.type !== "text" || typeof file?.content !== "string" || !file.filePath) return null;
    const less = await shrinkFile(call, { ...file, filePath: file.filePath, content: file.content, startLine: file.startLine ?? 1, numLines: file.numLines ?? 0 });
    return less && answer({ ...response, file: less.file }, less.note);
  }
  if (tool === "Grep" && typeof response.content === "string") {
    const text = await shrinkResult(call, response.content.replace(MATCHED_PATH, (path) => path.replace(/\\/g, "/")));
    return text === null ? null : answer({ ...response, content: text });
  }
  if (tool === "Glob" && Array.isArray(response.filenames)) {
    const text = await shrinkResult(call, response.filenames.join("\n").replace(/\\/g, "/"));
    return text === null ? null : answer({ ...response, filenames: [text] });
  }
  if (typeof response.stdout !== "string" || response.persistedOutputPath) return null;
  const text = await shrinkResult(call, response.stdout);
  return text === null ? null : answer({ ...response, stdout: text });
}
