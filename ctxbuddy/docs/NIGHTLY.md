# Nightly performance run (laptop off)

The loop runs in a Claude Code cloud session on a schedule:
diagnose (DevBuddy) → compile (CTX) → fix (agent) → prove (DevBuddy) → publish evidence → dashboard.

## Pieces

| Piece | File | What it does |
|---|---|---|
| Setup | `scripts/cloud-setup.sh` | Clones DevBuddy (`version_2_Mukesh`, read-only) next to CTXbuddy, builds both and the QuickCart demo. |
| Driver | `scripts/nightly.mjs` | Talks to the CTX MCP server over stdio (`diagnose`, `prove_fix`, `job_status`), so the nightly path is the same code an editor uses. Writes its own 3-hour approval for exactly the endpoints it loads. |
| Results | branch `perf-results` | `evidence/*.json` (contract v1) + `index.json`. The dashboard's **Cloud** source reads it from raw GitHub, so the hosted dashboard works with the laptop off. |
| Dashboard | `apps/web` → Performance | Local (router `GET /api/perf/evidence`), Cloud (`perf-results`), or Demo. Override the Cloud URL with `VITE_PERF_RESULTS_URL`, both when you build the dashboard and when you start the server. |

## Run it by hand

```bash
bash scripts/cloud-setup.sh
# QuickCart demo: diagnose + prove fix/batch-query, commit packets to perf-results locally
node scripts/nightly.mjs --publish
# your own app (a git repo; load only goes to 127.0.0.1):
node scripts/nightly.mjs --target ../my-app --config ../my-app.devbuddy.yml --diagnose \
  --prove fix/my-change@"POST /checkout" --graph ../my-app.rl --publish --push
```

`devbuddy.yml` comes from `java -jar ../devbuddy/agent/target/devbuddy-agent.jar init ../my-app --out my-app.devbuddy.yml`.
Write pages (POST/PUT/DELETE) must be listed under `pages.allowWrite` with a body under `pages.bodies`.

## Scheduled task prompt (Claude Code cloud, nightly 02:00 IST)

> Nightly performance run for CTXbuddy. Push only to the `perf-results` branch and to new `perf/nightly-<date>-<endpoint>` branches of mukeshs464/CTXbuddy; never push to DevBuddy and never to `main`.
> 1. `bash scripts/cloud-setup.sh` (from the CTXbuddy checkout).
> 2. `node scripts/nightly.mjs --publish` and read `.perf-work/last-run.json` (exit code 1 means a step failed or measured mostly errors).
> 3. For each diagnosis packet over its `targetP95Ms`: call the CTX `compile_context` tool with the packet's `seedSymbols` as `focusSymbols`, write a fix on a new branch of the target, then prove it with `node scripts/nightly.mjs --target <repo> --prove <branch>@"<METHOD> <path>" --publish`.
> 4. Open a pull request only for a PROVEN verdict, with the proof card numbers copied from the packet. Report BROKE SOMETHING and WORSE verdicts in the summary; never merge.
> 5. `git -C .perf-work/perf-results push origin perf-results`.

## Verified in a cloud container (2026-12-17)

`node scripts/nightly.mjs --publish` on the QuickCart demo (in-memory H2, 50 items per cart): diagnose wrote one packet (0% errors); `prove_fix` on `fix/batch-query` gave **PROVEN** in three runs (p95 at 100 users 36→20, 35→25, 29→21 ms; tests 4/4; answers identical); a deliberately wrong fix that ignores quantity gave **BROKE SOMETHING** (`totalCents` changed) while its tests still passed 4/4. The packets were committed to a local `perf-results` branch and rendered by the dashboard's Cloud source. These numbers are this container's, not the laptop Postgres results in PRODUCT_CONTEXT.md.

Options for your own app: `PERF_APP_START`, `PERF_TEST_CMD`, `PERF_READY_LOG` (log text meaning "really ready"), `PERF_TARGET_P95_MS`, and `--body '<json>'` after each `--prove`.

## Known limits (not verified yet)

- Pushing from a cloud session needs the Claude GitHub App on `mukeshs464/CTXbuddy` (claude.ai → connect GitHub). Without it `perf-results` stays in the session.
- Real Postgres runs: the QuickCart demo uses in-memory H2 by default; its `postgres` profile needs a Postgres server in the environment.
- `GIT_CONFIG_COUNT/KEY_n/VALUE_n` (set by some runners) break DevBuddy's git calls because its secret filter hides `*KEY*` variables but keeps the count; the MCP bridge drops them before starting DevBuddy. The proper fix belongs in DevBuddy's `AppEnv.hidden`.
