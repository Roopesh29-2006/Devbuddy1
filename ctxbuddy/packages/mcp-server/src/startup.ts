/**
 * The text that Claude Code sends before anything is said: its own instructions, tools, and what
 * every connector, plugin and skill adds. It goes out again with every step of a chat, so parts that
 * a project never uses cost the most of all. Sizes come from Claude Code's own log of the chat.
 */
import fs from "node:fs/promises";
import path from "node:path";
import { storeDir, writeWhole } from "./store.js";

export type OwnerKind = "claude" | "tool" | "app" | "connector" | "plugin" | "project";

/** One thing that can be switched off as a whole. */
export interface StartupPart {
  id: string;
  kind: OwnerKind;
  name: string;
  tokens: number;
  tools: number;
}

/** Parts of the desktop app that people may do without; the others keep the app itself working. */
const APP_EXTRAS: Record<string, string> = {
  Claude_Browser: "Built-in browser",
  "claude-artifacts": "Artifacts",
  "claude-in-chrome": "Claude in Chrome",
  "computer-use": "Computer use",
  visualize: "Inline visuals",
  "scheduled-tasks": "Scheduled tasks",
  "mcp-registry": "Connector search",
};
const APP_CORE = /^(?:ccd_|terminal$|claude-code-remote$|remote-devices$)/;
/** Tools of Claude Code that only some people use. Without the others an agent cannot work. */
export const OPTIONAL_TOOLS: ReadonlySet<string> = new Set([
  "Workflow", "NotebookEdit", "ReportFindings", "ScheduleWakeup", "SearchPlugins", "SuggestPluginInstall", "SuggestSkills",
  "SendUserFile", "ListAgents", "CronCreate", "CronDelete", "CronList", "PushNotification", "RemoteTrigger", "SavePlugin",
  "SearchSkills", "ListSkills", "ListPlugins", "SendToProject", "SendToProjectContext", "EnterWorktree", "ExitWorktree",
]);

const plain = (s: string) => s.replace(/[^\w-]+/g, "_");
const OURS = "ctx-compile";

/** Who a tool, instruction, skill or helper belongs to. */
export function ownerOfTool(tool: string): { id: string; kind: OwnerKind; name: string } {
  if (!tool.startsWith("mcp__")) return { id: `tool:${tool}`, kind: "tool", name: tool };
  return ownerOfServer(tool.slice(5).split("__")[0]);
}

export function ownerOfServer(server: string): { id: string; kind: OwnerKind; name: string } {
  const plugin = /^plugin[_:](.+)[_:]([^_:]+)$/.exec(server);
  if (plugin) return { id: `plugin:${plain(plugin[1])}`, kind: "plugin", name: plugin[1].replace(/_/g, "-") };
  if (APP_CORE.test(server)) return { id: "app", kind: "app", name: "Claude app" };
  if (APP_EXTRAS[server]) return { id: `server:${server}`, kind: "app", name: APP_EXTRAS[server] };
  const connector = /^[0-9a-f]{8}-[0-9a-f-]{27}$/.test(server) || server.startsWith("claude_ai_");
  return { id: `server:${server}`, kind: connector ? "connector" : "project", name: server.replace(/^claude_ai_/, "") };
}

export interface Attachment {
  type?: string;
  systemPrompt?: string[];
  tools?: Array<{ name: string; description?: string; schema?: unknown }>;
  addedLines?: string[];
  removedNames?: string[];
  addedNames?: string[];
  addedBlocks?: string[];
  content?: unknown;
}

export type Count = (text: string) => number;

/** The start-up text of one chat, kept up to date while its log is read. */
export class Startup {
  private parts = new Map<string, StartupPart & { from: Record<string, number>; names: string[] }>();

  constructor(private count: Count) {}

  private add(owner: { id: string; kind: OwnerKind; name: string }, from: string, text: string, tool?: string): void {
    const part = this.parts.get(owner.id) ?? { ...owner, tokens: 0, tools: 0, from: {}, names: [] };
    this.parts.set(owner.id, part);
    part.from[from] = (part.from[from] ?? 0) + this.count(text);
    if (tool) {
      part.tools++;
      part.names.push(tool.split("__").pop() as string);
    }
  }

  private drop(from: string): void {
    for (const p of this.parts.values()) delete p.from[from];
  }

  /** After /compact the lists are sent anew, and logged anew. */
  restart(): void {
    for (const from of ["names", "instructions", "skills", "agents"]) this.drop(from);
    for (const p of this.parts.values()) (p.tools = 0), (p.names = []);
  }

  /** True when the attachment is start-up text. */
  read(a: Attachment): boolean {
    if (a.type === "prompt_snapshot") {
      if (!a.tools?.length) return true;
      this.drop("prompt");
      this.drop("schemas");
      this.add({ id: "claude", kind: "claude", name: "Claude Code's own instructions" }, "prompt", (a.systemPrompt ?? []).join("\n"));
      for (const t of a.tools) {
        this.add(ownerOfTool(t.name), "schemas", JSON.stringify({ name: t.name, description: t.description, input_schema: t.schema }), t.name);
      }
      return true;
    }
    if (a.type === "deferred_tools_delta") {
      for (const line of a.addedLines ?? []) this.add(ownerOfTool(line.split(/[:\s]/)[0]), "names", `${line}\n`, line.split(/[:\s]/)[0]);
      return true;
    }
    if (a.type === "mcp_instructions_delta") {
      (a.addedBlocks ?? []).forEach((block, i) => {
        const owner = ownerOfServer((a.addedNames ?? [])[i] ?? "?");
        const title = /^This connector is named "([^"]+)"/m.exec(block)?.[1];
        this.add(owner, "instructions", block);
        if (title) this.parts.get(owner.id)!.name = title;
      });
      return true;
    }
    if (a.type === "skill_listing" && typeof a.content === "string") {
      for (const entry of a.content.split(/\n(?=- )/)) {
        const group = /^- ([\w-]+):[\w-]+/.exec(entry)?.[1];
        const server = group && this.parts.has(`server:${group}`) ? ownerOfServer(group) : null;
        const owner = server ?? (group ? pluginOwner(group) : { id: "skills", kind: "claude" as const, name: "Built-in and project skills" });
        this.add(owner, "skills", entry);
      }
      return true;
    }
    if (a.type === "agent_listing_delta") {
      for (const line of a.addedLines ?? []) {
        const group = /^- ([\w-]+):[\w-]+:/.exec(line)?.[1];
        this.add(group ? pluginOwner(group) : { id: "agents", kind: "claude", name: "Helper agents" }, "agents", line);
      }
      return true;
    }
    return false;
  }

  list(): Array<StartupPart & { toolNames: string[] }> {
    return Array.from(this.parts.values(), ({ from, names, ...p }) => ({
      ...p,
      toolNames: names,
      tokens: Object.values(from).reduce((a, b) => a + b, 0),
    })).filter((p) => p.tokens > 0);
  }
}

function pluginOwner(group: string): { id: string; kind: OwnerKind; name: string } {
  // The MCP server of a plugin is called plugin_<plugin>_<server>; its skills only <plugin>.
  return { id: `plugin:${plain(group.replace(/^plugin_(.+)_[^_]+$/, "$1"))}`, kind: "plugin", name: group.replace(/^plugin_(.+)_[^_]+$/, "$1").replace(/_/g, "-") };
}

/** Which part a tool call used: a skill or helper of a plugin counts for the plugin. */
export function usedPart(tool: string, input: Record<string, unknown>): string {
  const named = tool === "Skill" ? input.skill : tool === "Agent" ? input.subagent_type : undefined;
  const group = typeof named === "string" ? /^([\w-]+):/.exec(named)?.[1] : undefined;
  return group ? pluginOwner(group).id : ownerOfTool(tool).id;
}

export type Advice = "off" | "off-too" | "keep";

export interface Advised extends StartupPart {
  uses: number;
  advice: Advice;
  why: string;
}

/**
 * "off": a connector or plugin that this project never used, or one that is there twice.
 * "off-too": tools of Claude itself that this project never used; only taken away when asked.
 */
export function advise(parts: Array<StartupPart & { toolNames: string[] }>, uses: ReadonlyMap<string, number>): Advised[] {
  const twice = new Map<string, string>();
  const used = (p: StartupPart) => uses.get(p.id) ?? 0;
  const shared = parts.filter((p) => (p.kind === "connector" || p.kind === "plugin") && p.tools >= 5);
  for (const a of shared) {
    for (const b of shared) {
      if (a === b || twice.has(b.id)) continue;
      const names = new Set(b.toolNames);
      if (a.toolNames.filter((t) => names.has(t)).length < a.tools * 0.8) continue;
      // The copy that is used stays; when neither or both are, the one that costs less.
      if (used(a) < used(b) || (used(a) === used(b) && a.tokens >= b.tokens)) twice.set(a.id, b.name);
    }
  }
  /** On Windows, Claude has two shells and the text for both; many projects only ever use one. */
  const otherShell: Record<string, string> = { "tool:PowerShell": "tool:Bash", "tool:Bash": "tool:PowerShell" };
  return parts
    .map(({ toolNames: _names, ...p }) => {
      const n = uses.get(p.id) ?? 0;
      const shell = otherShell[p.id];
      if (shell && n === 0 && (uses.get(shell) ?? 0) >= 5 && parts.some((o) => o.id === shell)) {
        return { ...p, uses: n, advice: "off-too" as const, why: `not used, ${shell.slice(5)} is` };
      }
      const with_ = (advice: Advice, why: string): Advised => ({ ...p, uses: n, advice, why });
      if (p.id === `server:${OURS}`) return with_("keep", "CTXbuddy");
      if (twice.has(p.id)) return with_("off", `the same tools as ${twice.get(p.id)}`);
      if (p.kind === "connector" || p.kind === "plugin") return n === 0 ? with_("off", "not used") : with_("keep", `used ${n} time${n === 1 ? "" : "s"}`);
      if (p.kind === "tool") return n === 0 && OPTIONAL_TOOLS.has(p.name) ? with_("off-too", "not used") : with_("keep", n ? `used ${n} time${n === 1 ? "" : "s"}` : "part of Claude Code");
      if (p.kind === "app" && p.id !== "app") return n === 0 ? with_("off-too", "not used") : with_("keep", `used ${n} time${n === 1 ? "" : "s"}`);
      return with_("keep", p.kind === "project" ? "set up for this project" : "always needed");
    })
    .sort((a, b) => b.tokens - a.tokens);
}

interface LocalSettings {
  deniedMcpServers?: Array<{ serverName?: string }>;
  enabledPlugins?: Record<string, boolean>;
  permissions?: { deny?: string[] };
}

/** What `slim` added to a project's settings, so that `slim --undo` takes away exactly that. */
interface Added {
  servers: string[];
  plugins: string[];
  deny: string[];
  /** When, and how big the first request of a chat was until then. */
  at?: string;
  first?: number;
}

const settingsFile = (root: string) => path.join(root, ".claude", "settings.local.json");
const recordFile = (root: string) => path.join(storeDir(), "slim", `${path.resolve(root).replace(/[^a-zA-Z0-9]/g, "-")}.json`);

async function readJson<T>(file: string): Promise<T | null> {
  const raw = await fs.readFile(file, "utf-8").catch((e: NodeJS.ErrnoException) => {
    if (e.code === "ENOENT") return null;
    throw e;
  });
  if (!raw?.trim()) return null;
  try {
    return JSON.parse(raw) as T;
  } catch {
    throw new Error(`${file} is not valid JSON; fix it first. Nothing was changed.`);
  }
}

function without(settings: LocalSettings & Record<string, unknown>, added: Added): LocalSettings & Record<string, unknown> {
  const next = structuredClone(settings);
  if (next.deniedMcpServers) next.deniedMcpServers = next.deniedMcpServers.filter((s) => !added.servers.includes(s.serverName ?? ""));
  if (!next.deniedMcpServers?.length) delete next.deniedMcpServers;
  for (const p of added.plugins) if (next.enabledPlugins?.[p] === false) delete next.enabledPlugins[p];
  if (next.enabledPlugins && Object.keys(next.enabledPlugins).length === 0) delete next.enabledPlugins;
  if (next.permissions?.deny) next.permissions.deny = next.permissions.deny.filter((r) => !added.deny.includes(r));
  if (next.permissions?.deny?.length === 0) delete next.permissions.deny;
  if (next.permissions && Object.keys(next.permissions).length === 0) delete next.permissions;
  return next;
}

/** Names under which Claude Code may know a plugin: from a marketplace, or handed over by the app. */
async function pluginNames(plugin: string, home: string): Promise<string[]> {
  const user = await readJson<LocalSettings>(path.join(home, ".claude", "settings.json")).catch(() => null);
  const known = Object.keys(user?.enabledPlugins ?? {}).filter((k) => plain(k.split("@")[0]) === plugin);
  return known.length > 0 ? known : [`${plugin}@inline`];
}

/** Switches parts off in this project only. Returns the settings that were added. */
export async function switchOff(root: string, parts: StartupPart[], home: string, first?: number): Promise<Added> {
  const before = (await readJson<LocalSettings & Record<string, unknown>>(settingsFile(root))) ?? {};
  const earlier = await readJson<Added>(recordFile(root)).catch(() => null);
  const next = earlier ? without(before, earlier) : structuredClone(before);
  const added: Added = { servers: [], plugins: [], deny: [], at: new Date().toISOString(), first: earlier?.first ?? first };
  for (const p of parts) {
    if (p.id.startsWith("server:")) {
      const server = p.id.slice(7);
      // The first removes a server with its instructions; the second still hides its tools where the app adds the server itself.
      if (!next.deniedMcpServers?.some((s) => s.serverName === server)) added.servers.push(server);
      if (!next.permissions?.deny?.includes(`mcp__${server}__*`)) added.deny.push(`mcp__${server}__*`);
    } else if (p.id.startsWith("plugin:")) {
      const plugin = p.id.slice(7);
      for (const name of await pluginNames(plugin, home)) if (next.enabledPlugins?.[name] === undefined) added.plugins.push(name);
      if (p.tools > 0 && !next.permissions?.deny?.includes(`mcp__plugin_${plugin}_*`)) added.deny.push(`mcp__plugin_${plugin}_*`);
    } else if (p.id.startsWith("tool:") && !next.permissions?.deny?.includes(p.id.slice(5))) added.deny.push(p.id.slice(5));
  }
  if (added.servers.length) next.deniedMcpServers = [...(next.deniedMcpServers ?? []), ...added.servers.map((serverName) => ({ serverName }))];
  if (added.plugins.length) next.enabledPlugins = { ...next.enabledPlugins, ...Object.fromEntries(added.plugins.map((p) => [p, false])) };
  if (added.deny.length) next.permissions = { ...next.permissions, deny: [...(next.permissions?.deny ?? []), ...added.deny] };
  await writeWhole(recordFile(root), JSON.stringify(added));
  await fs.mkdir(path.join(root, ".claude"), { recursive: true });
  await fs.writeFile(settingsFile(root), `${JSON.stringify(next, null, 2)}\n`, "utf-8");
  return added;
}

/** What was switched off here before, to compare the chats since then with the ones before. */
export async function switchedOff(root: string): Promise<{ at: number; first: number } | null> {
  const added = await readJson<Added>(recordFile(root)).catch(() => null);
  return added?.at && added.first ? { at: Date.parse(added.at), first: added.first } : null;
}

/** Takes back what `switchOff` added; everything else in the file stays. False when there was nothing. */
export async function switchBackOn(root: string): Promise<boolean> {
  const added = await readJson<Added>(recordFile(root)).catch(() => null);
  if (!added) return false;
  const settings = await readJson<LocalSettings & Record<string, unknown>>(settingsFile(root));
  if (settings) await fs.writeFile(settingsFile(root), `${JSON.stringify(without(settings, added), null, 2)}\n`, "utf-8");
  await fs.rm(recordFile(root), { force: true });
  return true;
}
