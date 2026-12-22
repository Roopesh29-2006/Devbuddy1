# DevBuddy × CTX//COMPILE — product context for Claude Code

Handoff from planning chats (Dec 2026). Read this before planning or building anything that crosses both repos.

## What we are building

One performance-engineering product made of two existing codebases, joined by a contract, not a rewrite.

Local layout: `C:\hackathons\IITG_STARTUP\ctxbuddy` (github.com/mukeshs464/CTXbuddy, branch `main`) and `C:\hackathons\IITG_STARTUP\devbuddy` (github.com/Roopesh29-2006/Devbuddy1, branch `version_2_Mukesh`). DevBuddy is a team repo: work on Mukesh's branch, never push to `main` without the team.

- **CTX//COMPILE** (repo: `ctxbuddy`; npm workspaces `packages/compiler`, `router`, `mcp-server`, `pr-bot`, plus `apps/web`): AST context compiler (web-tree-sitter; TS/JS/Python), symbol graph (call edges, type refs, git co-change, cross-stack HTTP route links), IDF seeding + hub-damped personalized PageRank, 4 detail levels (Full Body → Smart Skeleton → Signature → Type Stub), confidence-gated router (fast vs frontier), Tree-sitter syntax gate with escalation, shadow parity checks, MCP server (`compile_context`, `expand_symbols`), OpenAI-compatible proxy, PR blast-radius bot, FinOps dashboard.
- **DevBuddy** (repo: `devbuddy`; modules `agent/`, `runner/`, `backend/`, `demo/`, `tools/`, `packaging/`): Java 21 (`runner/`, `agent/`), JDK HTTP server + SSE, OpenTelemetry tracing, load tests 10→100 users, 5 bottleneck rules, USL breaking point, auto-stop above 20% failures, HikariCP pool experiments, git-worktree fix proofs, evidence guard (AI numbers checked against run ledger), Gemini via Google ADK with the user's own key, approval gates, Relate code graph (.rl, Spring/Maven), Expo UI.

## The loop

Diagnose (DevBuddy) → Compile (CTX) → Fix (agent + router) → Prove (DevBuddy) → Guard (PR check).
Rule for every feature: **measure the problem, test a guess, prove the fix** under the same conditions. A feature that only flags issues does not ship.

## Contract between the repos

A shared JSON **evidence packet** per endpoint: endpoint, load profile, p50/p95/p99 per level, trace steps with counts and timings (e.g. `50 × findById`), suspected cause, rule that fired, experiment results, related symbols. DevBuddy writes it; CTX reads it to seed ranking (slow-path symbols get priority) and builds the code packet.

## MCP tools (planned)

`diagnose`, `compile`, `fix`, `prove_fix(endpoint, branch)`, `pr`.

### prove_fix — required behaviour (critical)
- Apply the fix in an isolated git worktree; never touch the user's working folder.
- Take a **baseline snapshot** of responses before the change.
- After the change: run the project test suite **and** a response comparison (at least 3 requests per endpoint) against the baseline.
- Run before/after back to back under the same load; a change counts only if it beats 10–15% run-to-run noise.
- Verdicts are computed by code, never by the AI: PROVEN, IMPROVED, NO REAL CHANGE, WORSE, **BROKE SOMETHING** (faster but output or tests differ — e.g. an eager-loading fix that changes results).
- Run as a background job; use per-session approval instead of a [y/n] prompt per step so agents can call it.

## Measured results (own demo apps only)
- DevBuddy, Spring Boot + PostgreSQL, POST /checkout at 100 users: baseline 1,082 ms p95 → batch-query fix 142 ms, 4/4 tests, PROVEN. Bigger pool alone: 1,126 → 601 ms (different baseline), still above the 500 ms target.
- CTX live A/B, 120-file app: 105.5 s → 57.0 s per answer, $0.403 → $0.259 per turn (36%), new input tokens 86,784 → 40,016 (54%).
Do not claim larger savings by multiplying separate effects; they don't stack.

## Performance modules to add (priority)
| P | Module | MCP tool | Proof |
|---|---|---|---|
| P1 | Database queries (N+1, missing index, scans, locks) | `analyze_queries` | EXPLAIN before/after, change on a DB copy, same load |
| P1 | LLM endpoint performance (TTFT, prompt size, caching, model choice in the app's own AI features) | `profile_llm_endpoint` | latency + cost per request + answer check |
| P1 | Per-PR performance budgets | `guard_pr` | block merge if p95 over target; post proof card |
| P2 | Migration safety | `check_migration` | migrate under load; error/latency spike |
| P2 | Runtime profiling (flame graph linked to CTX symbols) | `profile_endpoint` | hot function becomes the AI packet |
| P2 | Soak / memory leaks | `soak_test` | 30–60 min; fix flattens memory curve |
| P2 | External services (timeouts, retries) | `inject_latency` | fix survives the same fault |
| P2 | Caching experiments | `try_cache` | hit rate + latency; answer check for staleness |
| P3 | Frontend web vitals, bundle size | `web_vitals` | repeated Lighthouse runs, bundle diff |
| P3 | Capacity and cost | `capacity_plan` | USL + cost per 1,000 requests |
| P3 | Infra config tuning | `tune_config` | same experiment method as pool test |
| P3 | Realistic traffic replay | `replay_traffic` | profile from logs/HAR; spike and soak |

Each module needs a demo app with a planted problem. Soak and frontend need their own noise thresholds.

## AI cost layer (CTX extensions)
1. **Per-step model switching inside one task**: read/search → small model; plan → strong model; write → mid model, medium effort; check → no model or small. Classify steps by tool-call type. **Prompt cache is per model**: prefer switching effort on the same model; switch model only at phase boundaries and rebuild a small CTX packet there. Router needs a cache-aware cost model. Escalate failed steps.
2. **Intent compiler**: expand a short request into a spec + step plan grounded in the repo (real files, symbols, stack). Runs on a small model. Show the spec for a quick edit; ask 1–2 questions only if ambiguous. Risk: invented requirements. Measure revision rounds vs raw prompt.
3. **Cost up front**: "≈ ₹X with routing vs ≈ ₹Y on the top model for every step".

## Privacy (state precisely)
Local model: nothing leaves the machine. Own cloud key: compiled code packet goes to the chosen model after approval; secrets stripped. Team/VPC: only to hosted/allowed models. Keys live server-side or in `.env` (gitignored), never in the Expo client bundle.

## Open research questions
Q1 cost of mid-task model switch after cache loss · Q2 effort-only switching vs model switching · Q3 can tool-call type classify step difficulty · Q4 does repo-grounded expansion cut revision rounds · Q5 how often expansion adds unwanted requirements · Q6 noise thresholds for soak/frontend · Q7 index proof on a DB copy at 1M+ rows · Q8 which existing routers already do per-step or cache-aware routing.

## Suggested build order
1. Evidence packet contract + `prove_fix` with correctness checks.
2. `analyze_queries` with index proof.
3. `profile_llm_endpoint`.
4. `guard_pr`.
5. Per-step routing + intent compiler (after Q1–Q3).
