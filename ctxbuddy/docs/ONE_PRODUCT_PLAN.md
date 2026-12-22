# Plan: one product — evidence packet, strict prove_fix, one MCP, one dashboard, nightly cloud runs

## Context
CTX//COMPILE (`ctxbuddy`, TypeScript) and DevBuddy (`devbuddy`, Java 21, branch `version_2_Mukesh`) become one performance-engineering product joined by a JSON contract, not a rewrite. The user wants: (1) step 1 from PRODUCT_CONTEXT.md — the evidence packet contract and `prove_fix` with real correctness checks; (2) both exposed through one MCP server; (3) one combined dashboard; (4) runs on a schedule in the cloud so the laptop can be off.

What exploration found:
- DevBuddy **already has** `prove_fix` (`agent/.../proof/ProveTool.java`): git worktrees, tests before/after, step-up load on both, code-computed verdict incl. BROKE SOMETHING (`ProofVerdict.java`), and a non-interactive `chat --prove <ref> --page "<page>"` mode where the command is the consent.
- **Gap:** `AnswerCheck.java` compares only status classes and JSON *field names*. An N+1 "fix" that returns duplicate rows or wrong totals has the same field names, so it passes. This is the "fast but wrong" case the user asked to block.
- Noise threshold is `Thresholds.FIX_MIN_IMPROVEMENT = 0.20` (above the 10–15% noise) — keep.
- CTX MCP server (`packages/mcp-server/src/index.ts`) has `compile_context`, `expand_symbols`; dashboard is `apps/web` (React, Vercel).
- DevBuddy load tests are loopback-only (`runner/.../LoopbackGuard.java`, no override) → in the cloud, DevBuddy, the app under test and its DB must run on the same machine.

User decisions: cloud = **Claude Code cloud scheduled task**; dashboard shell = **CTX React app**; correctness = "whatever best enhances the cause" → strictest option: **values + array lengths + order, volatile fields ignored**.

## Step 1 — Evidence packet contract (both repos)
- New package `ctxbuddy/packages/contract/`: `evidence-packet.v1.schema.json` + zod types (`src/index.ts`) + `parseEvidencePacket()`.
- Packet (one per endpoint per run): `schemaVersion`, `runId`, `createdAt`, `repo{name,commit,branch}`, `endpoint{method,path}`, `loadProfile{levels,secondsPerLevel}`, `levels[]{users,p50,p95,p99,errors,errorsByClass}`, `traceSteps[]{name,count,totalMs}` (e.g. `findById ×50`), `suspectedCause{rule,text,confirmedByExperiment}`, `experiments[]`, `relatedSymbols[]{file,symbol}`, `correctness{baselineHash, sampleCount, diff}`, `verdict{result,beforeP95,afterP95,comparedAtUsers,broke[],lines[]}`, `ai{model,tokensIn,tokensOut,costUsd}` (optional, CTX fills).
- Copy the schema into `devbuddy/contract/evidence-packet.v1.schema.json` (pinned copy; a test in each repo checks the two files are byte-identical when both are present).
- DevBuddy writer: new `agent/.../evidence/EvidencePacket.java` (record + `toJson`) built from existing `RateJson`/`StepUps` levels and `ProofVerdict.Result.toJson()`; written to `<dataRoot>/evidence/<runId>-<endpoint>.json` after every step-up and every proof.
- CTX reader: `compile_context` gets optional `evidencePath`; `relatedSymbols` + trace step names become PageRank seeds (reuse existing `focusSymbols` path in `packages/compiler/src/compiler.ts`).

## Step 2 — prove_fix correctness (DevBuddy)
- Extend `proof/AnswerCheck.java` (keep the field-name check, add):
  - Record a **canonical value fingerprint** per response: sorted-key JSON, each leaf value SHA-256-hashed (raw values never stored), array lengths, array order.
  - Volatile fields ignored by default (`id`, `*Id`, `createdAt`, `updatedAt`, `timestamp`, `traceId`) plus a user list `--ignore-fields` / config.
  - Determinism probe: the 3 baseline requests must agree with each other; fields that differ *within* baseline are auto-marked volatile (prevents false BROKE SOMETHING on random data).
  - `Diff` gains `rowCountChanged`, `orderChanged`, `valuesChanged` with the field paths.
- Baseline is taken on the **before** worktree, compared on **after**, same request bodies (already how `ProveTool.run` sequences it).
- `ProofVerdict.decide`: any of those diffs → BROKE SOMETHING (already wired via `answers().same()`); add the new reasons to the lines.
- Tests in `agent/src/test/...`: unit tests for fingerprint/compare (duplicates, dropped rows, reordered, changed total, volatile timestamp ignored); a verdict test "faster + duplicate rows → BROKE SOMETHING".
- Demo in `demo/quickcart-demo`: two branches — `fix/batch-query` (correct, expect PROVEN) and `fix/eager-join-dup` (JOIN FETCH that duplicates lines, faster, expect BROKE SOMETHING).

## Step 3 — One MCP server (ctxbuddy/packages/mcp-server)
- Add tools next to `compile_context`/`expand_symbols`:
  - `diagnose(repoPath, appStart, baseUrl)` → starts DevBuddy rate run as a background job, returns `jobId`.
  - `prove_fix(endpoint, ref, repoPath, testCmd?)` → background job running `devbuddy-agent chat --prove <ref> --page "<endpoint>" ...`; returns `jobId` immediately (avoids editor timeouts).
  - `job_status(jobId)` → progress lines (DevBuddy prints `Proof: ` prefix) and, when done, the evidence packet.
  - `read_evidence(endpoint?)` → latest packets.
- New `src/devbuddy.ts`: locate jar (`DEVBUDDY_JAR` env or `../devbuddy/agent/target/devbuddy-agent.jar`), spawn with `child_process`, never pass secrets on the command line; `GOOGLE_API_KEY` inherited from env only.
- Approval: per-session approval file `.perf/approval.json` (endpoint pattern + expiry) created from the dashboard or CLI; without it the tools refuse. DevBuddy's safety caps (loopback, stop at 20% failures) unchanged.

## Step 4 — Combined dashboard (ctxbuddy/apps/web)
- Add a `Performance` mode to `TopNav` / `App.tsx`: Endpoints table (severity, p95, cause), Proof cards (port `devbuddy/agent/src/main/resources/ui/proofcard.js` to a React component), request-flow view (port `flow.js` logic), keep existing CTX tabs (Compile, FinOps, Compare) as the other modes.
- Data source abstraction `src/perfData.ts`: (a) local — router server serves `.perf/evidence/*.json` via new `GET /perf/evidence` in `packages/router/src/server.ts`; (b) cloud — reads packets from the `perf-results` branch of the CTXbuddy GitHub repo (public raw URLs), so it works on Vercel while the laptop is off.
- Demo-data fallback like existing `demoData.ts`.

## Step 5 — Nightly cloud run (Claude Code scheduled task)
- Cloud environment setup script (committed as `ctxbuddy/scripts/cloud-setup.sh`): install Java 21 + Maven wrapper deps, Node 22, Postgres (apt) — cloud runners may not have Docker, so quickcart runs with local Postgres or its default profile; clone `devbuddy` branch `version_2_Mukesh` next to `ctxbuddy`.
- Schedule (via `/schedule`, nightly 02:00 IST) prompt: build both, start demo app, run `diagnose`, for any endpoint over budget build a CTX packet and attempt a fix on a new branch `perf/nightly-<date>-<endpoint>`, run `prove_fix`, commit evidence packets to `perf-results` branch of CTXbuddy, open a PR only for PROVEN fixes. Never push to devbuddy `main`.
- Gemini: not needed for `--prove`/rate runs (verdicts are code); leave `GOOGLE_API_KEY` unset in the cloud env unless chat diagnosis is wanted.
- To verify before relying on it: that the cloud environment can reach both repos and run Postgres; if it can't run the second repo, the setup script clones it over HTTPS (both are public).

## Out of scope now
analyze_queries, profile_llm_endpoint, guard_pr, per-step routing (steps 2–5 of the product build order).

## Verification
1. `cd ctxbuddy && npm run build && npm test` — contract parse tests, MCP tool registration tests (pattern of `packages/mcp-server/src/init.test.ts`).
2. `cd devbuddy && runner\mvnw.cmd -f runner\pom.xml install && agent\mvnw.cmd -f agent\pom.xml package` — new AnswerCheck/ProofVerdict tests pass.
3. End to end on quickcart: `prove_fix` via MCP on `fix/batch-query` → PROVEN with packet written; on `fix/eager-join-dup` → BROKE SOMETHING naming the duplicated rows. Packet validates against the schema in both languages.
4. Dashboard: `npm run build:all`, open Performance mode, see both proof cards from local packets; then switch source to `perf-results` branch.
5. Cloud: run the scheduled task once manually ("Run now"), confirm packets appear on `perf-results` and in the Vercel dashboard with the laptop's local services stopped.
