# Later list

Improvements that are wanted but not scheduled. Security items live in
`security-backlog.md`; schema changes in `migration-backlog.md`.

## Runner

1. **Per-platform runner builds (Build 2B-0c).** The shaded runner jar bundles
   `ai.relatedb:relate` with its native library for all five platforms (darwin-arm64,
   darwin-x64, linux-arm64, linux-x64, win32-x64): about 50 MB compressed, about 120 MB of
   natives uncompressed. Build one jar per platform from Relate's classifier jars
   (`osx-aarch_64`, `osx-x86_64`, `linux-aarch_64`, `linux-x86_64`, `windows-x86_64`) and
   ship only the matching one. `RelateNative.PINS` then only needs that platform's hash, and
   a jar on the wrong platform must fail with a clear message.

## Runner angiogram (Build 2B-1a)

2. **Map measurements onto graph nodes.** The next angiogram step: put span timings and DB call
   counts onto the Method / Datastore nodes `trace` shows.
3. **Endpoints with path variables** (`/orders/{id}`): `measure` refuses them. It needs a way
   to fill in values (from the plan or seeded data) and to match `http.route` templates.
4. **Configurable sample ratio.** 2% is a constant (`AgentConfig.SAMPLE_RATIO`). Slow apps may
   want more. `aim --sample` would need `measure` to read the ratio back from the live folder.
5. **Retention for trace files.** The live trace file grows forever and run folders are never
   deleted (about 400 MB per 60 s demo run). Add rotation of the live file and a `runs` cleanup.
6. **Dye on Spring Data interfaces.** Method instrumentation of repository interface methods
   produces no spans; the agent's own spring-data instrumentation covers them today. Revisit
   when the mapping needs repository methods that spring-data does not report.
7. **Bash/macOS/Linux versions of `fetch-agent.ps1` and `start-demo.ps1`.**
8. **Detect dropped spans directly.** Today drops are inferred from fewer sampled traces than
   expected. The agent's own self-metrics (`otel.sdk.span.processor.*`) would report it
   exactly, but metrics are off.

## Runner angiogram: real database + breaking point (Build 2B-1b-1)

9. **Profile-aware datastore detection (proposal only, not built).** Scanning the QuickCart demo
   now shows both `Datastore:H2` and `Datastore:POSTGRESQL`. `trace POST /checkout` reaches
   both through POSSIBLE edges from `CartItemRepository.findById(..)`. Why: `GraphBuilder`
   links every repository to every relational driver in the pom (the service table) and ignores
   Spring profiles. The pom has both drivers, and only the active profile decides which one is
   used.
   - The input already exists: `ConfigFactsExtractor` records `spring.datasource.kind` per
     profile (`H2` for `default`, `POSTGRESQL` for `postgres`, each with path and line).
   - Proposal: when datasource-kind facts exist, link repositories to the datastore of the
     `default` profile's kind (still POSSIBLE). Keep the other drivers as Datastore nodes tagged
     with their profile (`profile: postgres`) and give their edges a `profile` property, so
     `ask trace --profile postgres` can choose. With no datasource facts, keep today's rule
     (every driver).
   - **The angiogram can confirm it.** The measured traces carry `db.system` on every DB span
     (`h2` or `postgresql`), so a measured run shows which datastore was actually used. Map
     `db.system` to the Datastore node and mark that edge as observed. This fits item 2 (mapping
     measurements onto graph nodes) and is the next task.
10. **A step-up warm-up long enough for JIT.** The default warm-up (10 s at the first level's
    users) is short. On H2 the latencies were still falling during the levels (p50 59 ms at 10
    users, 23 ms at 200), so the first level's p95, which the breaking-point rule compares
    against, may be too high. Options: a warm-up "until stable" (stop when p50 stops falling,
    with a cap), or a longer default.
11. **Repeat a level before calling a breaking point.** One 30 s level is a single sample. Re-run
    the level that broke the rule (and the one before) and report the breaking point only if
    the rule holds again. The rule would then be "p95 > 2x in two runs".
12. **A pre-existing flaky test.** `LoadGeneratorTest.connectionFailuresAreIoErrors` failed once
    in the full suite (`requests() > 0` was false) and passed 3 of 3 runs on its own.
    Investigate (Windows connection-refused timing, or port reuse after `server.stop(0)`).

## Runner angiogram: measurements on the map (Build 2B-1b-2)

13. **Measure the transaction boundary.** In the demo, most of a checkout's time is the
    controller's own time: inside `CheckoutController.checkout` but outside the
    `CheckoutService.checkout` span (80% on Postgres at 50 users, 69-71% on H2). That gap
    includes Spring's `@Transactional` proxy (getting a connection, the commit). Our hypothesis is
    Hikari connection-pool wait (default pool 10, 50 users), but it is not measured. Options:
    enable the agent's Hikari/JDBC pool instrumentation or metrics for the run, or dye
    `TransactionInterceptor.invoke`. Then the map can say "waiting for a database connection".
14. **Overloads are matched by name to the first key.** The agent reports method names only, so
    `price(int)` and `price(long)` both land on the first overload (`match: "by-name"`). A
    `code.lineno` from the agent, if allowlisted later, could pick the right one.
15. **Recursive methods count their time twice in `totalMsPerRequest`.** A span whose ancestor is
    the same method adds its duration again. Self time is correct. Fix: skip the total of a span
    whose ancestor matched the same node.
16. **Orphan spans are counted against the endpoint's time.** A span whose parent is not in the
    trace is unmatched, and its self time goes into the unmatched share even though it may run
    outside the request's server span (async work). None appeared in the demo runs. If they do,
    report them apart and keep them out of the share.
17. **Ranking colors in a UI.** `selfShare` is stored for every node per run, ready for a heat
    color on the graph view. Nothing draws it yet.
18. **Datastore detection (item 9) can now use the observed edge.** `OBSERVED_DATASTORE` says
    which datastore a run really hit. Item 9's profile-aware rule could prefer it when one exists.
