import { spawn, type ChildProcess } from "node:child_process";
import { stopTree } from "../appRun.js";

export interface StartOptions {
  command: string;
  cwd: string;
  env: NodeJS.ProcessEnv;
  /** Any answer from this address means the app is ready. */
  health: string;
  readyTimeoutSeconds: number;
  /** The app's own output; ignored when absent. */
  onOutput?: (text: string) => void;
}

export async function answers(url: string, init: RequestInit = {}, timeoutMs = 2000): Promise<Response | null> {
  try {
    const res = await fetch(url, { ...init, signal: AbortSignal.timeout(timeoutMs) });
    await res.arrayBuffer();
    return res;
  } catch {
    return null;
  }
}

/** Starts an app and waits until it answers; the function it returns stops it with everything it started. */
export async function startSession(o: StartOptions): Promise<() => Promise<void>> {
  if (await answers(o.health)) throw new Error(`port ${new URL(o.health).port} is in use`);
  const child: ChildProcess = spawn(o.command, {
    cwd: o.cwd,
    env: o.env,
    shell: true,
    stdio: o.onOutput ? ["ignore", "pipe", "pipe"] : "ignore",
    windowsHide: true,
    detached: process.platform !== "win32",
  });
  child.stdout?.on("data", (c: Buffer) => o.onOutput?.(String(c)));
  child.stderr?.on("data", (c: Buffer) => o.onOutput?.(String(c)));
  let failed = false;
  child.on("error", () => (failed = true));
  const until = Date.now() + o.readyTimeoutSeconds * 1000;
  while (!(await answers(o.health))) {
    if (failed || child.exitCode !== null || Date.now() > until) {
      await stopTree(child);
      throw new Error("the app did not start");
    }
    await new Promise((r) => setTimeout(r, 200));
  }
  return () => stopTree(child);
}

/** Runs a command to its end; its output goes to `onOutput`, never to stdout, which belongs to the MCP connection. */
export function runCommand(command: string, cwd: string, env: NodeJS.ProcessEnv, onOutput: (text: string) => void): Promise<number> {
  return new Promise((resolve) => {
    const child = spawn(command, { cwd, env, shell: true, stdio: ["ignore", "pipe", "pipe"], windowsHide: true });
    child.stdout.on("data", (c: Buffer) => onOutput(String(c)));
    child.stderr.on("data", (c: Buffer) => onOutput(String(c)));
    child.on("error", () => resolve(127));
    child.on("close", (code) => resolve(code ?? 1));
  });
}
