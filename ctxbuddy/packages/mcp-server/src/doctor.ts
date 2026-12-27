import { spawnSync } from "node:child_process";
import fs from "node:fs";
import net from "node:net";
import os from "node:os";
import path from "node:path";
import { hasDiskIndex } from "@ctx-compile/compiler";
import { readAppConfig } from "./appConfig.js";
import { installCommand } from "./appRun.js";
import { checkApproval, cliCommand, locateJar, locateRunnerJar } from "./devbuddy.js";
import { filterFiles } from "./filters.js";
import { checkFilters } from "./filtersCommand.js";
import { resolveMcpServerDistPath } from "./init.js";
import { uncommitted } from "./perfTools.js";
import { isOurStatusLine } from "./setup.js";

export interface Check {
  name: string;
  /** "fail" stops a feature from working; "warn" is needed only for part of it. */
  state: "ok" | "warn" | "fail";
  detail: string;
  fix?: string;
}

function json(file: string): any {
  try {
    return JSON.parse(fs.readFileSync(file, "utf-8"));
  } catch {
    return null;
  }
}

export function portFree(port: number): Promise<boolean> {
  return new Promise((resolve) => {
    const probe = net.connect({ port, host: "localhost" });
    probe.setTimeout(1000);
    probe.once("connect", () => (probe.destroy(), resolve(false)));
    probe.once("timeout", () => (probe.destroy(), resolve(true)));
    probe.once("error", () => resolve(true));
  });
}

export async function runDoctor(repo: string, options: { home?: string } = {}): Promise<Check[]> {
  const root = path.resolve(repo);
  const at = (...p: string[]) => path.join(root, ...p);
  const checks: Check[] = [];
  const add = (name: string, ok: boolean, detail: string, fix?: string, state: "warn" | "fail" = "fail") =>
    checks.push({ name, state: ok ? "ok" : state, detail, ...(ok || !fix ? {} : { fix }) });
  const setup = cliCommand(`setup "${root}"`);

  const [major, minor] = process.versions.node.split(".").map(Number);
  add("Node", major > 20 || (major === 20 && minor >= 6), `version ${process.versions.node}`, "Install Node 20.6 or newer.");

  const server = json(at(".mcp.json"))?.mcpServers?.["ctx-compile"]?.args?.[0];
  const ours = resolveMcpServerDistPath();
  add(
    "MCP server",
    typeof server === "string" && fs.existsSync(server),
    typeof server !== "string" ? "not in .mcp.json" : fs.existsSync(server) ? server : `${server} does not exist`,
    setup
  );
  if (!fs.existsSync(ours)) add("Build", false, `${ours} does not exist`, "npm run build (in the CTXbuddy folder)");

  const local = json(at(".claude", "settings.local.json"));
  const hooks = local?.hooks ?? {};
  const have = ["UserPromptSubmit", "PreToolUse", "PostToolUse", "SessionStart"].filter((e) =>
    JSON.stringify(hooks[e] ?? "").includes("mcp-server/dist/hook.js")
  );
  add("Hooks", have.length === 4, have.length === 4 ? "installed" : `${have.length} of 4 installed; run setup again`, setup, "warn");
  // The first of these files that has a setting decides.
  const settings = [local, json(at(".claude", "settings.json")), json(path.join(options.home ?? os.homedir(), ".claude", "settings.json"))];
  const line = settings.map((s) => s?.statusLine?.command).find(Boolean);
  add("Status line", Boolean(line), !line ? "none" : isOurStatusLine(line) ? "installed (for Claude Code in a terminal)" : "your own", setup, "warn");
  if (settings.map((s) => s?.disableAllHooks).find((v) => v !== undefined)) {
    add("Hooks allowed", false, '"disableAllHooks" is set, so hooks and the status line are off', "Remove it from Claude Code's settings.json.", "warn");
  }
  const filters = filterFiles(root);
  if (filters.length > 0) {
    const files = filters.map((f) => f.file).join(", ");
    if (!(await checkFilters(root)).ok) add("Output filters", false, `problems in ${files}`, cliCommand(`filters "${root}"`), "warn");
    else if (filters.some((f) => !f.trusted)) add("Output filters", false, `${files}: the project's file is not trusted, so it is not used`, cliCommand(`filters trust "${root}"`), "warn");
    else add("Output filters", true, files);
  }
  const indexed = await hasDiskIndex(root);
  add("Code index", indexed, indexed ? "ready" : "not made yet", "It is made by the first compile_context call.", "warn");

  const java = spawnSync(process.env.DEVBUDDY_JAVA || "java", ["-version"], { encoding: "utf-8", windowsHide: true });
  const javaVersion = Number(/version "(\d+)/.exec(`${java.stderr}${java.stdout}`)?.[1] ?? 0);
  add(
    "Java",
    javaVersion >= 21,
    javaVersion ? `version ${javaVersion}` : "not found",
    "Install Java 21 or newer (needed for diagnose and prove_fix)."
  );
  const jar = locateJar();
  const built = Boolean(jar && locateRunnerJar(jar));
  add(
    "DevBuddy",
    built,
    built ? String(jar) : jar ? "devbuddy-runner.jar is missing" : "not built",
    "In the devbuddy folder: runner/mvnw -f runner/pom.xml install, then agent/mvnw -f agent/pom.xml package. Or set DEVBUDDY_JAR."
  );

  const file = at("devbuddy.yml");
  if (!fs.existsSync(file)) add("devbuddy.yml", false, "missing", setup);
  else {
    try {
      const cfg = readAppConfig(file);
      const start = cfg.command ?? cfg.jar;
      add("devbuddy.yml", !cfg.local || Boolean(start), start ? `${start} on port ${cfg.port}` : "no start command", `Set start.command in ${file}`);
      if (cfg.local) {
        const install = installCommand(cfg.appDir);
        if (install) add("Packages", false, "not installed", `${install.split(" ").slice(0, 2).join(" ")} (in ${cfg.appDir})`);
        const free = await portFree(cfg.port);
        add("Port", free, `${cfg.port} is ${free ? "free" : "in use"}`, "Stop the program that uses it, or change target.port.");
      }
      add("Tests", Boolean(cfg.testCommand), cfg.testCommand ?? "none", `Set test.command in ${file}; without it prove_fix cannot check them.`, "warn");
    } catch (e) {
      add("devbuddy.yml", false, (e as Error).message, `Fix ${file}`);
    }
  }
  const refusal = await checkApproval(root, ["*"]);
  add("Approval", !refusal, refusal ? (/ expired at /.test(refusal) ? "expired" : "none for load tests") : "load tests allowed", cliCommand(`approve --repo "${root}" --endpoint "*" --hours 8`), "warn");
  const dirty = uncommitted(root);
  add("Git", !dirty, dirty ?? "clean", undefined, "warn");
  return checks;
}

export function formatChecks(repo: string, checks: Check[]): string {
  const mark = { ok: "ok  ", warn: "note", fail: "FAIL" };
  const bad = checks.filter((c) => c.state === "fail").length;
  return [
    `[ctx-compile doctor] ${path.resolve(repo)}`,
    ...checks.flatMap((c) => [`  ${mark[c.state]}  ${c.name}: ${c.detail}`, ...(c.fix ? [`        fix: ${c.fix}`] : [])]),
    bad ? `${bad} problem${bad === 1 ? "" : "s"} to fix.` : "Everything needed is in place.",
  ].join("\n");
}
