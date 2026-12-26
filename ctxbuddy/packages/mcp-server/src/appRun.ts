import { spawn, spawnSync, type ChildProcess } from "node:child_process";
import fs from "node:fs";
import path from "node:path";
import type { AppConfig } from "./appConfig.js";

const HIDDEN = /KEY|SECRET|TOKEN|PASSWORD/i;

/** What the app may see of this environment: DevBuddy's rule, no secrets unless the config names them. */
export function appEnv(cfg: AppConfig, env: NodeJS.ProcessEnv = process.env): NodeJS.ProcessEnv {
  const out: NodeJS.ProcessEnv = {};
  for (const [k, v] of Object.entries(env)) {
    if (!HIDDEN.test(k) || cfg.passEnv.includes(k)) out[k] = v;
  }
  // A Python virtual environment is not part of a git copy, so use the one next to the real app.
  const venv = [".venv", "venv"]
    .map((d) => path.join(cfg.appDir, d, process.platform === "win32" ? "Scripts" : "bin"))
    .find((d) => fs.existsSync(d));
  if (venv) {
    const name = Object.keys(out).find((k) => k.toUpperCase() === "PATH") ?? "PATH";
    out[name] = `${venv}${path.delimiter}${out[name] ?? ""}`;
  }
  return out;
}

/** The install command a fresh copy of a Node project needs, or null when there is nothing to install. */
export function installCommand(dir: string): string | null {
  const has = (f: string) => fs.existsSync(path.join(dir, f));
  if (!has("package.json") || has("node_modules")) return null;
  let pkg: Record<string, unknown>;
  try {
    pkg = JSON.parse(fs.readFileSync(path.join(dir, "package.json"), "utf-8"));
  } catch {
    return null;
  }
  const count = (k: string) => Object.keys((pkg[k] as object) ?? {}).length;
  if (count("dependencies") + count("devDependencies") === 0) return null;
  if (has("pnpm-lock.yaml")) return "pnpm install --frozen-lockfile --prefer-offline";
  if (has("yarn.lock")) return "yarn install --frozen-lockfile";
  if (has("package-lock.json") || has("npm-shrinkwrap.json")) return "npm ci --prefer-offline --no-audit --no-fund";
  return "npm install --no-package-lock --prefer-offline --no-audit --no-fund";
}

/**
 * Installs packages in a copy that has none. They are never linked to the user's own
 * node_modules: removing the copy could then delete the files behind the link.
 */
function ensurePackages(dir: string, env: NodeJS.ProcessEnv): number {
  const command = installCommand(dir);
  if (!command) return 0;
  console.error(`[ctx-compile] ${command}`);
  return spawnSync(command, { cwd: dir, env, shell: true, stdio: ["ignore", 2, 2], windowsHide: true }).status ?? 1;
}

/** `target/*.jar` -> the newest matching jar, without the "-plain" ones Spring Boot also writes. */
export function findJar(dir: string, pattern: string): string {
  const full = path.resolve(dir, pattern);
  if (!pattern.includes("*")) return full;
  const name = new RegExp(
    `^${path.basename(full).replace(/[.+?^${}()|[\]\\]/g, "\\$&").replace(/\*/g, ".*")}$`
  );
  const folder = path.dirname(full);
  const found = (fs.existsSync(folder) ? fs.readdirSync(folder) : [])
    .filter((f) => name.test(f) && !f.endsWith("-plain.jar"))
    .map((f) => path.join(folder, f))
    .sort((a, b) => fs.statSync(b).mtimeMs - fs.statSync(a).mtimeMs);
  if (!found[0]) throw new Error(`no jar matches ${pattern} in ${dir}`);
  return found[0];
}

/** cmd.exe finds neither `./mvnw` nor, on some computers, `mvnw.cmd` in the current folder. */
export function localScript(command: string, cwd: string, win = process.platform === "win32"): string {
  if (!win) return command;
  const [first] = command.split(" ", 1);
  const name = first.replace(/^\.[\\/]/, "");
  const found = [name, `${name}.cmd`, `${name}.bat`].find((f) => /\.(?:cmd|bat)$/i.test(f) && fs.existsSync(path.join(cwd, f)));
  return found ? `.\\${found}${command.slice(first.length)}` : command;
}

function runToEnd(command: string, cwd: string, env: NodeJS.ProcessEnv): Promise<number> {
  return new Promise((resolve) => {
    const child = spawn(localScript(command, cwd), { cwd, env, shell: true, stdio: "inherit", windowsHide: true });
    child.on("error", () => resolve(127));
    child.on("close", (code) => resolve(code ?? 1));
  });
}

/** `ctx-compile start-app` / `test-app`: prepares the folder, then runs the config's own command there. */
export async function runApp(verb: "start-app" | "test-app", cfg: AppConfig, dir: string): Promise<number> {
  const env = appEnv(cfg);
  if (fs.existsSync(path.join(cfg.appDir, ".env")) && !fs.existsSync(path.join(dir, ".env"))) {
    console.error("[ctx-compile] this copy has no .env file (it is not in git); the app must start without it");
  }
  const installed = ensurePackages(dir, env);
  if (installed !== 0) return installed;
  if (verb === "test-app") {
    if (!cfg.testCommand) throw new Error(`${cfg.file} has no test.command`);
    return runToEnd(cfg.testCommand, dir, env);
  }
  if (cfg.command) return runToEnd(cfg.command, dir, env);
  if (!cfg.jar) throw new Error(`${cfg.file} has no start.command and no start.jar`);
  if (cfg.build) {
    const built = await runToEnd(cfg.build, dir, env);
    if (built !== 0) return built;
  }
  return runToEnd(`java ${cfg.javaArgs} -jar "${findJar(dir, cfg.jar)}" ${cfg.appArgs}`, dir, env);
}

/** Ends a process we started, and everything it started. Resolves once they are gone, so the port is free again. */
export async function stopTree(child: ChildProcess, maxWaitMs = 5000): Promise<void> {
  if (child.pid === undefined || child.exitCode !== null) return;
  if (process.platform === "win32") {
    spawnSync("taskkill", ["/pid", String(child.pid), "/T", "/F"], { windowsHide: true, stdio: "ignore" });
    return;
  }
  const group = -child.pid; // started detached, so it leads its own group
  const signal = (name: NodeJS.Signals | 0) => {
    try {
      return process.kill(group, name);
    } catch {
      return false; // nothing of the group is left
    }
  };
  signal("SIGTERM");
  const until = Date.now() + maxWaitMs;
  while (signal(0)) {
    if (Date.now() > until) {
      signal("SIGKILL");
      return;
    }
    await new Promise((r) => setTimeout(r, 50));
  }
}
