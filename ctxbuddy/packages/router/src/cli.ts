#!/usr/bin/env node
import path from "node:path";
import { createRouterServer } from "./server.js";

const port = Number(process.env.PORT ?? 4100);
const host = process.env.HOST ?? "127.0.0.1";
const defaultRepoPath = path.resolve(
  process.env.CTX_COMPILE_REPO ?? process.cwd()
);

const enableWatcher = process.env.CTX_WATCH !== "0";

const handle = createRouterServer({
  port,
  host,
  enableWatcher,
  webDir: process.env.CTX_WEB_DIR,
  config: {
    defaultRepoPath,
  },
});

const info = await handle.start(port, host);
console.log(`[@ctx-compile/router] Listening on ${info.url}`);
if (!["127.0.0.1", "::1"].includes(info.host)) {
  console.log(
    process.env.CTX_ADMIN_TOKEN
      ? "[@ctx-compile/router] Open to the network: other computers need the admin token."
      : "[@ctx-compile/router] Open to the network, but CTX_ADMIN_TOKEN is not set: other computers get only /health, and chat completions with a workspace key."
  );
}
console.log(`[@ctx-compile/router] Default repo: ${defaultRepoPath}`);
console.log(
  `[@ctx-compile/router] Auto-Sync watcher: ${enableWatcher ? "enabled" : "disabled"}`
);
console.log(
  `[@ctx-compile/router] SQLite store: ${handle.router.db.filePath}`
);
console.log(
  `[@ctx-compile/router] Endpoints: GET /health, GET /api/watch, GET/POST /api/workspaces, GET/POST/DELETE /api/workspaces/:id/keys, GET/POST /api/config, POST /api/config/test, POST /api/github/load, GET /api/telemetry, GET /api/calibration, POST /api/calibration/config, POST /api/calibration/run, POST /api/compile, POST /api/expand, POST /api/simulate-route, POST /api/compare, POST /v1/chat/completions`
);

const shutdown = async (signal: string) => {
  console.log(`\n[@ctx-compile/router] Received ${signal}, shutting down...`);
  await handle.stop();
  process.exit(0);
};

process.on("SIGINT", () => void shutdown("SIGINT"));
process.on("SIGTERM", () => void shutdown("SIGTERM"));
