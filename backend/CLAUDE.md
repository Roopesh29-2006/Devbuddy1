# DevBuddy (code folder: Proofix)

Paste a GitHub repo link; DevBuddy finds which user journeys break the app, at how many
users, why, and proves a fix under the same load. Later: a Capacity Diff on every pull request.

## Architecture (target)
- One deterministic, non-AI Spring Boot orchestrator: state machine, budgets, safety limits, approvals.
- Four Gemini agents (Gemini API, NOT Groq): Repository Understanding, Workload Intelligence,
  Performance and Investigation, Fix and Verification.
- Two human approvals: (1) the test plan, (2) the verified fix. Then open a PR.
- Isolated sandbox, k6 load, OpenTelemetry (runner `angio`, Build 2B-1a), resource limits, auto-cancel.
- Principle: measurements decide; Gemini plans and explains. Unconfirmed causes are labelled hypotheses.

## Current state
Java 21, Spring Boot 4.1.2. Auth (JWT), projects, GitHub repo snapshots, Maven/Gradle parsers
(unused), 821 tests. Build 1 (Run model) done: orchestrator skeleton with a fake worker.
Build 2A done: runner keys and the runner API (a separate runner claims and advances its
owner's Runs). The backend has no Gemini, sandbox, k6 or investigation yet; Build 2B-2a adds a
local chat agent (`agent/`, Gemini via Google ADK) that runs on the user's machine.

## Run model (`com.proofix.backend.run`, migration V2)
- A Run is one analysis of one repo: QUEUED -> ANALYZING -> AWAITING_PLAN_OK -> TESTING ->
  INVESTIGATING -> AWAITING_FIX_OK -> DONE; FAILED and CANCELLED are also final.
  The allowed moves are in `RunTransitions`; retry = a new Run, never reopen a final one.
- **One rule:** only `RunStateMachine.transition` changes a Run's status (validates, locks
  the row, writes a `run_events` row; illegal move -> 409). `Run.moveTo` and Run's setters
  are package-private; `RunStatusMutationGuardTest` keeps other callers out.
- `run` = model, state machine, `RunLifecycle` (owner-scoped user actions, caps),
  `RunWorkerOps` (locked worker steps). `run.api` = `/api/runs`. `run.worker` = poller,
  reaper, `RunExecutor` and `FakeRunExecutor`.
- `devbuddy.runner.fake.enabled` (default false): turns on the fake worker. When false
  nothing claims Runs. `devbuddy.runner.scheduling.enabled` (false in tests) runs the
  poller and reaper. Limits: `devbuddy.runs.max-active-per-user` (3),
  `devbuddy.runs.max-unfinished-per-user` (10), budgets in `devbuddy.runs.defaults.*`.
- Tests run only against `proofix_test` (`TestDatabaseGuard` refuses anything else).
  Always `mvn clean` before tests.

## Runner keys and runner API (Build 2A, migrations V3 and V4)
- `runnerkey` = `/api/runner-keys` (JWT): create returns the plaintext key ONCE
  (`dbr_` + 43 URL-safe chars); only its SHA-256 hex is stored. Never log, store or return a
  key, its hash or an Authorization header. Cap: `devbuddy.runner-keys.max-active-per-user` (5).
  Every request re-checks the key (revoked or expired -> 401 at once); `last_used_at` <= 1/min.
- `/api/runner/**` has its own security chain (`SecurityConfig`, order 1): runner key (401)
  -> `X-Runner-Version` >= `devbuddy.runner.api.min-version` (426) -> `X-Runner-Instance`
  `^[A-Za-z0-9._-]{1,63}$` (400) -> 64 KB body cap (413). A JWT never works there and a runner
  key never works on user endpoints. None of these filters is a global servlet filter.
- **The key is the security boundary.** The instance id is a correctness label chosen by the
  runner, NOT a credential. `runs.runner_id` = `<keyId>:<instanceId>`; `runs.last_runner_id`
  keeps the last holder (never cleared). Every per-Run call does one locked, owner-scoped
  lookup and checks runner_id (or last_runner_id); anything else -> 404, same body as a
  missing Run. No runner body ever carries a user id.
- Endpoints: `claim` (owner's oldest QUEUED Run only, `SKIP LOCKED`; body none or `{}`),
  `runs/{id}/heartbeat` (no body; `{cancelRequested, status}`), `runs/{id}/report-analysis`
  (strict schema v1 plan, stored redacted with `redactedFields`; commands are untrusted text,
  never executed by the server), `runs/{id}/fail` (`{code, reason}`; reason sanitized,
  redacted, capped at 500).
- **Runner contract:** generate a fresh random instance id on every process start; heartbeat
  every 10 s (reaper timeout 30 s); stop when `cancelRequested` is true or `status` is not the
  phase you are working on.
- **Who wins:** a cancel beats a successful report (pending cancel -> CANCELLED, plan not
  stored); a runner-reported failure beats a pending cancel (stays FAILED, never CANCELLED).
  Report only from ANALYZING, once; otherwise 409.
- `FailureCode` holds the codes and their fix hints (server-side only; a runner never supplies
  hint text). RUNNER_LOST and BUDGET_EXCEEDED are set by the reaper only; /fail rejects them.
  The enum must match `runs_failure_code_check` (`FailureCodeTest`).
- `GET /api/runs/{id}` shows `plan` and `failure {code, reason, fixHint}`; `GET /api/runs` is a
  slim summary (`hasPlan`, `failureCode`), never the plan body.
- **`FakeRunExecutor` is for local development only.** It claims QUEUED Runs of ANY user, so
  it must not run next to the runner API; a startup WARNING says so when both are enabled
  (`devbuddy.runner.api.enabled`, default true).

## Runner (`runner/`, Builds 2B-0a, 2B-0b-1, 2B-0b-2, 2B-0c)
- Separate Maven module at the repo root (sibling of `backend/`, not a reactor child). Plain
  Java 21, no Spring; deps Jackson 2.23.0 (via jackson-bom), SnakeYAML 2.4, javaparser-core 3.28.2
  (parse only, JAVA_21), ai.relatedb:relate 1.2.0 (embedded Cypher graph store; brings JNA 5.19.1) +
  JUnit 5 only. Build/test with `runner/mvnw`. The shaded jar bundles Relate's natives for 5 platforms.
  `java -jar runner/target/devbuddy-runner.jar scan <repoPath> [--out facts.json] [--graph g.rl]`;
  `... ask <g.rl> uses|needs|impacted-by <NAME>` / `... ask <g.rl> trace <METHOD> <PATH>`.
- **Local-first:** the runner reads the repo on the user's machine; the server never sees code.
  2B-0a does NOT call the server, Gemini or Docker. The backend Maven/Gradle parsers move in 2B-0b.
- `scan` -> `ScanResult` (file names and sizes only) -> `StackDetector` (rule table in
  `RuleTable`, data not branches) -> `ConfigFactsExtractor` (Build 2B-0b-1: VERIFIED Maven and
  Spring Boot config facts with path/line evidence; secret values never stored) -> `SourceFacts`
  (Build 2B-0b-2: endpoints, `entry.mainClass` from `@SpringBootApplication`, env var names from
  `@Value`/`System.getenv`, read from `src/main/java` with JavaParser; parser messages never kept)
  -> code graph (Build 2B-0c, `graph` package: `GraphSources` own pass <= 5,000 files ->
  `GraphSummarizer` -> `TypeIndex`/`CallResolver` (no symbol solver) -> `GraphBuilder`, rule tables
  in `GraphRules`; uncertain edges are POSSIBLE, unresolved calls counted, async/event/AOP/reflection
  -> `GRAPH_NOT_COVERED` + incomplete) -> `facts.json` schemaVersion 4 (deterministic: fixed order,
  LF, no timestamps, no absolute paths; `endpoints` + `endpointsComplete` + `graph`). With `--graph`
  `GraphStore` writes the Relate file (temp + atomic replace; outside the scanned repo only) and
  `ask` (`GraphQueries`) answers read-only with fixed Cypher shortest paths (depth 25, 1,000
  answers). Schema and rules: `runner/README.md`.
- **Relate native:** only `graph.store` touches Relate (`RelateAccessGuardTest`); `RelateNative`
  verifies the native against pinned SHA-256 values in a runner-owned cache dir before first use and
  refuses `RELATE_LIB`. Tests set `-Ddevbuddy.native.dir=target/relate-native`.
- **Before every commit:** `bash tools/secret-scan.sh` (staged diff; exits 1 on findings;
  `--self-check` proves it catches planted samples).
- **Safety rules (do not weaken):** every path from git or the walk goes through `PathGuard`
  (inside root, never follow symlinks/junctions); `GitProcess` is the only process launcher and
  allows exactly `ls-files`, `rev-parse HEAD`, `status --porcelain`; `MarkerReader` is the only
  content reader (marker files, the config allowlist and `*.java` below `src/main/java` only, never
  `src/test`; <= 2 MB, NOFOLLOW); `.env*` files are reported by path and
  never opened. `PathGuardTest`, `SymlinkSafetyTest` and `SecretNeverLeaksTest` guard these.
- **Angiogram (Build 2B-1a, `angio` package + `cli.AngioCommand`):** `angio aim|measure|verify-agent`.
  `DyeAim` (in `graph.store`, read-only) -> agent method include list. `AgentConfig` -> declarative
  `otel.yaml`: `otlp_file/development` to a file, 2% trace sampling, Hibernate off, plain accessors
  not dyed. `LoadGenerator`: virtual threads, caps 200 users / 5 min / 1M requests.
  `TraceFile`: DB calls per request. `PlainSummary`. OpenTelemetry agent pinned to 2.33.1
  (`OtelAgent` = `tools/angio/otel-agent.properties`, size + SHA-256, never committed).
  **Safety rules (do not weaken):** `LoopbackGuard` (literal localhost/127.0.0.1/[::1] and
  loopback-only resolution, no override, no redirects, no proxy). Output only below the DevBuddy
  data folder (`AngioPaths`, `-Ddevbuddy.data.dir`). The runner launches no process;
  `tools/angio/start-demo.ps1` starts the app after `verify-agent`.
  Demo app: `demo/quickcart-demo` (Boot 4.1.2, H2, `ANGIO-SLOW (N+1)` in `CheckoutService`).
  2B-1b-1: `angio stepup` (`StepUp`: breaking point) and `start-demo.ps1 -Db postgres` (pinned container, env-only password).
  2B-1b-2: `angio map` + `ask runs|hotspots`: Run nodes BESIDE the code graph (`RunStore`, temp copy + atomic replace; `SpanMatcher` attribute allowlist; run id = folder name only).
  2B-1b-3: `ConnectionPool:HikariCP` node + POOLS (scan), `HikariDataSource[getConnection]` dyed, `MEASURED_POOL`; `aim --sample`, `start-demo.ps1 -PoolSize/-Sample` (runtime only, `live\demo-start.json`).
- Fixtures: names the root `.gitignore` hides are stored as `__node_modules` / `__target` and
  renamed by `Fixtures.load`; no `.env` is committed (tests write a random canary).
- 2B-2a (runner side): **429, or 503 with Retry-After = `rateLimited`**: never errors or in the
  times, never a breaking point (a fully limited level stops early), on the Run node. Never dodge
  a limiter (no extra headers, no retries; `RateLimitTest`). The step-up loop is `angio.StepUpRun`
  (listener: progress + skip remaining levels), one run `angio.Measurement`; `GraphQueries.pages|
  pools|existingKeys`; `runner/mvnw install` also installs `devbuddy-runner:lib` for the agent.

## Agent (`agent/`, Build 2B-2a): `chat`
- Standalone Maven module beside `runner/` (own mvnw). Deps: `devbuddy-runner:lib`, Google ADK
  `com.google.adk:google-adk` 1.15.0, jackson-bom 2.23.0 (aligned to Relate; `DependencyVersionsTest`).
  The runner never depends on the agent; the agent never touches Relate (`ModuleBoundaryTest`).
  `java -jar agent/target/devbuddy-agent.jar chat --graph g.rl --base-url http://localhost:8080
  [--body-file f] [--model m] [--target-p95-ms n]`, `chat --list`, `chat --resume <id> ...`. Details: `agent/README.md`.
- Gemini via ADK, model `--model` > `DEVBUDDY_MODEL` > `gemini-3.5-flash-lite`. Key only from
  `GOOGLE_API_KEY` (passed explicitly, Gemini API mode); missing -> one line, exit 2. **Never
  print, log or save the key.** Only network: the Gemini API (ADK's OpenTelemetry stays no-op).
- Fixed tools, neutral words (`NeutralWordsTest`): `list_pages`, `describe_page`, `list_runs`,
  `run_hotspots` (read-only, wrap GraphQueries/RunQueries, no evidence/file names passed on),
  `run_stepup` (caps via `StepUpRun.prepare` + 5-120 s/level -> `Budget` 5 tests / 10 min,
  injected clock, re-checked per level -> `Approver` y/n in OUR code -> step-up with progress),
  `set_target` (2B-2b-1), `submit_report` (structured report, two shapes; adds "tested with the
  rate limiter on"; renderer shows readable names, never raw keys).
- **2B-2b-1: our code decides, the model never overclaims.** Response-time target (`verdict`
  package; default slowest 5% under 1000 ms, `--target-p95-ms`/`set_target`, saved, carried over on
  resume): `run_stepup` gives per-level `meetsTarget` (p95 under target AND errors < 1%),
  `meetsTargetUpToUsers` (from the lowest level) and the verdict line, printed by our code at the
  top of the report ("Target not met" heading when missed). `findings.Findings` (MANY_DB_CALLS and
  SLOW_DB_STEP = possible cause, POOL_WAIT = SYMPTOM, UNEXPLAINED_TIME = limit) in `run_hotspots`
  and `run_stepup`. Evidence guard (`evidence.Ledger`/`NumberCheck`): every ref value and every
  number in report claims and follow-up replies must match this chat's measurements (1%, 1 ms,
  0.5 pp, percent = share, half the last digit from 2 significant digits; typed numbers only as
  bare counts in replies); one retry, then a report claim is removed ("Removed: a claim not backed
  by measurements.") and a reply gets a warning line; "measured" only when citing a possible-cause
  finding, else downgraded; fix always "proposed (untested)"; proof "Not yet tested" (model's
  ignored); untested-suggestion note on replies; every check saved as a `check` entry.
  **No demo words or numbers in agent `src/main`** (`NoHardcodingTest`; `BookingsFixtureTest` is an
  unrelated second app); every threshold/tolerance/default in `com.proofix.agent.Thresholds`.
  Note: the root `.gitignore` hides any folder named `target`, so never name a package `target`.
- Saved chats: `<data folder>/chats/<id>.json` (`%LOCALAPPDATA%\DevBuddy\chats`), never in a git
  tree; every string through `Redact` (key, absolute paths); graph by file name only, no base URL.
- Model failures (`ModelErrors`, whole cause chain): one redacted line with Google's HTTP status and
  message, saved as a notice, chat stops. Key rejected (400 API_KEY_INVALID/401/403) or 404 -> exit 2;
  other 400 -> 1; 429/5xx or no answer in 90 s -> 3 retries (2/4/8 s, injected sleeper, a line each:
  "Gemini is busy, retrying ...") then 5. `--debug`: redacted cause chain to stderr. `chat --check`:
  one real call with all seven declarations, prints one OK line; 404 suggests gemini-flash-latest or
  gemini-flash-lite-latest. slf4j-nop silences SLF4J's warning. `chat --list` in local time.
  Declarations must pass `DeclarationRules` (Gemini refuses an OBJECT with empty properties: a tool
  without parameters sends none). Max 30 model calls per question. Tests: `ScriptedLlm` (ADK
  `BaseLlm`), no real AI or network.

## Rules
- Make no change outside the task I give you; show the plan before editing.
- Never commit secrets. Never touch the database without asking.
- Small commits, tests with each change.
- Scope cuts for now: no security scanner, no Groq, no frontend, no Gradle. OpenTelemetry is
  allowed for the angiogram (runner `angio`, the pinned Java agent) only.