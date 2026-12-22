#!/usr/bin/env node
/**
 * CTX//COMPILE — One-Command Full-Stack Dev Launcher
 *
 * Launches:
 *   1. Adaptive Router API & OpenAI Proxy (`node packages/router/dist/cli.js` with CTX_WATCH=1)
 *   2. Web Dashboard (`npm run dev --prefix apps/web`)
 *
 * Usage:
 *   node scripts/dev.mjs          Start full stack
 *   node scripts/dev.mjs --check  Verify workspace entrypoints and exit 0
 */

import { spawn, spawnSync } from "node:child_process";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const REPO_ROOT = path.resolve(__dirname, "..");

const IS_WIN = process.platform === "win32";
const CHECK_ONLY = process.argv.includes("--check");

const ENTRYPOINTS = [
  {
    name: "compiler",
    relPath: "packages/compiler/dist/index.js",
  },
  {
    name: "router",
    relPath: "packages/router/dist/cli.js",
  },
  {
    name: "mcp-server",
    relPath: "packages/mcp-server/dist/cli.js",
  },
  {
    name: "web",
    relPath: "apps/web/package.json",
  },
  {
    name: "benchmarks",
    relPath: "benchmarks/run.mjs",
  },
];

function abs(relPath) {
  return path.join(REPO_ROOT, relPath);
}

function runWorkspaceBuild() {
  console.log("[dev] Built artifacts missing — running `npm run build` first...");
  const result = spawnSync("npm", ["run", "build"], {
    cwd: REPO_ROOT,
    stdio: "inherit",
    shell: IS_WIN,
  });
  if (result.status !== 0) {
    console.error(`[dev] Workspace build failed with exit code ${result.status ?? 1}.`);
    process.exit(result.status ?? 1);
  }
}

function runCheck() {
  let allOk = true;
  console.log("[dev --check] Verifying CTX//COMPILE workspace entrypoints:");
  for (const ep of ENTRYPOINTS) {
    const exists = fs.existsSync(abs(ep.relPath));
    const badge = exists ? "OK     " : "MISSING";
    console.log(`  [${badge}] ${ep.name.padEnd(11)} -> ${ep.relPath}`);
    if (!exists) allOk = false;
  }
  if (!allOk) {
    console.error("[dev --check] One or more entrypoints are missing. Run `npm run build`.");
    process.exit(1);
  }
  console.log("[dev --check] All workspace entrypoints verified.");
  process.exit(0);
}

function pipePrefixed(stream, prefix, target) {
  let buffer = "";
  stream.on("data", (chunk) => {
    buffer += chunk.toString("utf-8");
    const lines = buffer.split(/\r?\n/);
    buffer = lines.pop() ?? "";
    for (const line of lines) {
      target.write(`${prefix} ${line}\n`);
    }
  });
  stream.on("end", () => {
    if (buffer.length > 0) {
      target.write(`${prefix} ${buffer}\n`);
      buffer = "";
    }
  });
}

function terminateChild(child) {
  if (!child || child.killed || child.exitCode !== null) return;
  if (IS_WIN && child.pid) {
    spawnSync("taskkill", ["/pid", String(child.pid), "/t", "/f"], {
      stdio: "ignore",
    });
    return;
  }
  try {
    child.kill("SIGTERM");
  } catch {
    // Process already exited
  }
}

function main() {
  if (CHECK_ONLY) {
    runCheck();
    return;
  }

  const routerCliPath = abs("packages/router/dist/cli.js");
  if (!fs.existsSync(routerCliPath)) {
    runWorkspaceBuild();
  }

  const routerPort = process.env.PORT ?? "4100";

  console.log("");
  console.log("================================================================");
  console.log("  CTX//COMPILE — Full-Stack Dev Environment");
  console.log("----------------------------------------------------------------");
  console.log("  Dashboard  : http://localhost:5173");
  console.log(`  Router API : http://localhost:${routerPort} (OpenAI Proxy: /v1)`);
  console.log("  Auto-Watch : enabled (CTX_WATCH=1)");
  console.log("  Press Ctrl+C to stop both services cleanly.");
  console.log("================================================================");
  console.log("");

  const routerChild = spawn(process.execPath, [routerCliPath], {
    cwd: REPO_ROOT,
    env: {
      ...process.env,
      CTX_WATCH: process.env.CTX_WATCH ?? "1",
    },
    stdio: ["ignore", "pipe", "pipe"],
  });

  const webChild = spawn("npm", ["run", "dev", "--prefix", "apps/web"], {
    cwd: REPO_ROOT,
    env: { ...process.env },
    shell: IS_WIN,
    stdio: ["ignore", "pipe", "pipe"],
  });

  pipePrefixed(routerChild.stdout, "[router]", process.stdout);
  pipePrefixed(routerChild.stderr, "[router]", process.stderr);
  pipePrefixed(webChild.stdout, "[web]   ", process.stdout);
  pipePrefixed(webChild.stderr, "[web]   ", process.stderr);

  let shuttingDown = false;
  function shutdown(signal, exitCode = 0) {
    if (shuttingDown) return;
    shuttingDown = true;
    console.log(`\n[dev] Received ${signal} — shutting down router and web dashboard...`);
    terminateChild(routerChild);
    terminateChild(webChild);
    setTimeout(() => process.exit(exitCode), 200);
  }

  process.on("SIGINT", () => shutdown("SIGINT", 0));
  process.on("SIGTERM", () => shutdown("SIGTERM", 0));

  routerChild.on("exit", (code) => {
    if (!shuttingDown) {
      console.error(`[router] Exited unexpectedly with code ${code ?? 0}`);
      shutdown("router-exit", code ?? 1);
    }
  });

  webChild.on("exit", (code) => {
    if (!shuttingDown) {
      console.error(`[web] Exited unexpectedly with code ${code ?? 0}`);
      shutdown("web-exit", code ?? 1);
    }
  });
}

main();
