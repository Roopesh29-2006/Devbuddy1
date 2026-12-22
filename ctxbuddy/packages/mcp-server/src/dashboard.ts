import { spawn, spawnSync } from "node:child_process";
import fs from "node:fs";
import path from "node:path";
import { CLI_PATH } from "./devbuddy.js";
import { portFree } from "./doctor.js";

const FIRST_PORT = 4100;

function openBrowser(url: string): void {
  const [cmd, args] =
    process.platform === "win32"
      ? ["cmd", ["/c", "start", "", url]]
      : [process.platform === "darwin" ? "open" : "xdg-open", [url]];
  spawn(cmd as string, args as string[], { stdio: "ignore", detached: true }).on("error", () => undefined).unref();
}

/** Starts the dashboard for `repo` on this computer only, and opens it. Runs until stopped. */
export async function runDashboard(repo: string, open = true): Promise<number> {
  const root = path.resolve(path.dirname(CLI_PATH), "..", "..", "..");
  const webApp = path.join(root, "apps", "web");
  const webDir = path.join(webApp, "dist");
  const server = path.join(root, "packages", "router", "dist", "cli.js");
  const npm = (args: string, cwd: string) => {
    if (spawnSync(`npm ${args}`, { cwd, stdio: "inherit", shell: true }).status !== 0) throw new Error(`npm ${args} failed in ${cwd}`);
  };
  if (!fs.existsSync(server)) npm("run build", root);
  if (!fs.existsSync(path.join(webDir, "index.html"))) {
    if (!fs.existsSync(path.join(webApp, "node_modules"))) npm("install", webApp);
    npm("run build", webApp);
  }

  let port = FIRST_PORT;
  while (!(await portFree(port))) if (++port > FIRST_PORT + 20) throw new Error(`No free port from ${FIRST_PORT} to ${port}`);
  const url = `http://127.0.0.1:${port}/#project`;
  const child = spawn(process.execPath, [server], {
    cwd: root,
    stdio: ["ignore", "ignore", "inherit"],
    env: { ...process.env, PORT: String(port), HOST: "127.0.0.1", CTX_COMPILE_REPO: path.resolve(repo), CTX_WEB_DIR: webDir },
  });
  const ended = new Promise<number>((resolve) => child.on("exit", (code) => resolve(code ?? 0)));
  process.on("exit", () => child.kill());
  for (const signal of ["SIGINT", "SIGTERM"] as const) process.on(signal, () => child.kill(signal));

  const until = Date.now() + 30_000;
  while (child.exitCode === null && Date.now() < until) {
    if (await fetch(`http://127.0.0.1:${port}/health`).then((r) => r.ok, () => false)) {
      console.log(`Dashboard for ${path.resolve(repo)}: ${url}\nPress Ctrl+C to stop it.`);
      if (open) openBrowser(url);
      return ended;
    }
    await new Promise((r) => setTimeout(r, 200));
  }
  child.kill();
  throw new Error("The dashboard server did not start");
}
