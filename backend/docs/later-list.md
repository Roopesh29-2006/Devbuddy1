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
