# Combined dashboard (CTXbuddy × DevBuddy)

The top bar has **Home** (intro page with the loop and measured results), **CTXbuddy** (the CTX//COMPILE dashboard, unchanged), **DevBuddy** and **SafeBuddy**. Links: `#ctxbuddy`, `#devbuddy`, `#safebuddy`.

The SafeBuddy page shows the saved security results of the project that the server was started for: holes with their proof, what a person has to look at, what was not checked, and the fixes that were tried. It reads `GET /api/security`, which answers only to this computer, also when the dashboard is hosted. More: [SAFEBUDDY.md](SAFEBUDDY.md).

The DevBuddy page has two tabs:
- **Live dashboard**: DevBuddy's own page, unchanged, with only the chat hidden. It includes the telemetry tiles (OS CPU, process CPU, RAM, JVM heap, RPS, p95, errors), the CPU and memory chart, the request flow, response time per level, the all-endpoints sweep, the live math, the PR proof card and the report.
- **Evidence & proofs**: packets from MCP `diagnose`/`prove_fix` runs (Local) and the nightly run (Cloud). If Local has no runs, it opens on Cloud.

## Run it (Windows)

Shortest way: double-click `start.cmd` in the ctxbuddy folder. It builds if needed, opens two windows (router and dashboard; keep both open) and opens http://localhost:5173. DevBuddy must still be built once:

```
cd devbuddy
runner\mvnw.cmd -f runner\pom.xml install
agent\mvnw.cmd -f agent\pom.xml package

cd ..\ctxbuddy
npm install && npm run build
node packages\router\dist\cli.js          REM terminal 1: router on 4100
cd apps\web && npm install && npm run dev  REM terminal 2: open the URL it prints
```

Click DevBuddy, then **Start DevBuddy**. The router finds the jar at `..\devbuddy\agent\target\devbuddy-agent.jar`; set `DEVBUDDY_JAR` if it is elsewhere. No Gemini key is needed because the chat is hidden.

## How the embed works

The router starts `java -jar devbuddy-agent.jar ui --no-browser --port 4101`, which is DevBuddy's standalone page. It then runs a small proxy on `127.0.0.1:4102` that:
- accepts only Host `127.0.0.1:4102` or `localhost:4102`;
- adds DevBuddy's session token, so the token never reaches the browser;
- rewrites Host and Origin to what DevBuddy expects;
- allows framing only from localhost pages;
- adds `/__ctx/hide-chat.css` to hide the chat pane.

DevBuddy's own security checks still run unchanged. Start and stop requests are refused unless they come from loopback. Ports can be changed with `DEVBUDDY_UI_PORT` and `DEVBUDDY_PROXY_PORT`. The code is in `packages/router/src/devbuddyBridge.ts`.

Verified in a cloud container (2026-12-18):
- On the QuickCart demo, Clone & Scan found 2 endpoints and Attach succeeded.
- A Quick Check on `GET /health` at 10/25/50 users drove the request flow, the per-level chart and the telemetry. The result was HEALTHY, p95 under 10 ms, with no page errors.

## How many users

| Where | How |
|---|---|
| Live dashboard | The **levels** box in the repo bar, e.g. `10,25,50,100,200` |
| MCP `diagnose` | `users` argument (1–10000). It sets `load.targetUsers` in a copy of `devbuddy.yml` under `.perf/configs/`; the original file is not changed. |
| Nightly script | `--users N` |
| MCP `prove_fix` | Fixed at 10, 25, 50, 100. DevBuddy's `chat --prove` has no levels flag yet. |

Proposed DevBuddy change, for the team; it has not been pushed. Add a `--levels 10,50,200` option to `chat --prove` and pass it into `ProveTool` in place of `Thresholds.PROOF_DEFAULT_LEVELS`. CTX's `prove_fix` would then get a `users` argument too.

Known DevBuddy bug: `AppEnv.hidden` removes `GIT_CONFIG_KEY_n` (the name contains KEY) but keeps `GIT_CONFIG_COUNT`, so git fails with "missing config key". CTX strips all `GIT_CONFIG_*` variables before starting DevBuddy.
