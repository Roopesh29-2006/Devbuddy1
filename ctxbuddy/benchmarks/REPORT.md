# Context Compiler — Before vs. After Benchmark Report

> Generated automatically by `node benchmarks/run.mjs` on 2026-12-25T05:17:32.043Z (Node v22.16.0).

## Executive Summary

Evaluated **10 realistic coding tasks** across two codebases — a deterministic 12-file polyglot TypeScript/Python microservice fixture (`benchmarks/fixtures`) and the live `COMPILER_FOR_AI` monorepo (`packages/`) — comparing naive full-file agent reads (**Baseline A**) and full-repo context dumps (**Baseline B**) against **`@ctx-compile/compiler`** (Tree-sitter AST + Personalized PageRank 3-tier context packets) paired with **Complexity-Aware Adaptive Routing**.

### Headline Results @ 2,500-Token Budget

- **Token Reduction vs. Naive Full-File Agent (Baseline A):** **85.6%** weighted (`11,171` → `1,614` avg tokens/task)
- **Token Reduction vs. Full Repo Dump (Baseline B):** **97.2%** weighted (`57,585` → `1,614` avg tokens/task)
- **Core Symbol Recall @ 2500:** **100.0%** (35/35 ground-truth target symbols captured; **100.0%** in Tier-1 Full Body; **100.0%** @ 4,000 tokens)
- **Average Warm Compile Latency:** **14.10 ms**
- **Adaptive Routing Split:** **5/10 (50.0%)** routed to Fast ($0.15/1M) · **5/10** routed to Frontier ($2.50/1M) · **100.0%** alignment with expected task difficulty
- **Projected Dollar Cost Reduction (Compiler + Adaptive Router):**
  - vs. Baseline A (Naive Full-File Agent @ Frontier): **89.4%** (`$27.93` → `$2.97` per 1,000 agent turns; compiler token compression alone saves **85.6%**)
  - vs. Baseline B (Full Repo Dump @ Frontier): **97.9%** (`$143.96` → `$2.97` per 1,000 agent turns)

## Indexed Codebases

| Suite | Target Path | Files | AST Symbols | Graph Edges | Full Repo Tokens | Cold Index Time |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| synthetic-microservice | `benchmarks/fixtures` | 12 | 99 | 166 | 10,046 | 1855.57 ms |
| real-compiler-repo | `packages` | 102 | 872 | 2605 | 2,47,741 | 3250.51 ms |

## Budget Sweep Comparison (All 10 Tasks)

Pricing model: Frontier = **$2.50 / 1M input tokens** (used for Baselines A & B, and for compiled tasks with `complexity >= 0.55`); Fast = **$0.15 / 1M input tokens** (for compiled tasks with `complexity < 0.55`).

| Strategy / Budget | Avg Tokens | Token Red. vs Naive (A) | Token Red. vs Full (B) | Core Symbol Recall | Avg Latency | Fast / Frontier | $/1K Turns (Compiler Only) | $/1K Turns (+ Router) | Cost Red. vs A | Cost Red. vs B |
| --- | ---: | ---: | ---: | ---: | ---: | :---: | ---: | ---: | ---: | ---: |
| Baseline B — Full Repo Dump | 57,585 | — | 0.0% | 100.0% | — | 0 / 10 | $143.96 | $143.96 | — | 0.0% |
| Baseline A — Naive Full-File Agent | 11,171 | 0.0% | 80.6% | 100.0% | — | 0 / 10 | $27.93 | $27.93 | 0.0% | 80.6% |
| **Compiler @ 1500 tok + Router** | **1,179** | **89.4%** | **98.0%** | **100.0%** (35/35) | 17.52 ms | 7 / 3 | $2.95 | **$1.18** | **95.8%** | **99.2%** |
| **Compiler @ 2500 tok + Router** | **1,614** | **85.6%** | **97.2%** | **100.0%** (35/35) | 14.10 ms | 5 / 5 | $4.04 | **$2.97** | **89.4%** | **97.9%** |
| **Compiler @ 4000 tok + Router** | **2,081** | **81.4%** | **96.4%** | **100.0%** (35/35) | 13.52 ms | 5 / 5 | $5.20 | **$4.14** | **85.2%** | **97.1%** |

## Suite Breakdown (@ 2,500-Token Budget)

| Suite | Tasks | Avg Naive (A) Tok | Avg Full (B) Tok | Avg Compiled Tok | Tok Red. vs A | Tok Red. vs B | Symbol Recall | Fast/Frnt | Cost Red. vs A | Cost Red. vs B |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | :---: | ---: | ---: |
| synthetic-microservice | 8 | 3,211 | 10,046 | 1,655 | 48.5% | 83.5% | 100.0% | 4/4 | 63.4% | 88.3% |
| real-compiler-repo | 2 | 43,012 | 2,47,741 | 1,450 | 96.6% | 99.4% | 100.0% | 1/1 | 97.1% | 99.5% |

## Per-Task Breakdown (Budget = 2,500 Tokens)

| Task ID | Suite | Diff | Baseline A (Naive) | Baseline B (Full) | Compiled Tok | Red. vs A | Recall | Tiers (T1/T2/T3) | Edit Cmplx | Route | Latency | Cost Red. vs A |
| --- | --- | --- | ---: | ---: | ---: | ---: | ---: | :---: | ---: | :---: | ---: | ---: |
| `fix-rate-limiter-retry` | synthetic | low | 1,469 (2f) | 10,046 | 965 | 34.3% | 100.0% (3/3) | 6/1/0 | 0.05 | fast | 11.95 ms | 96.1% |
| `fix-fraud-velocity-threshold` | synthetic | low | 1,509 (2f) | 10,046 | 979 | 35.1% | 100.0% (3/3) | 6/1/0 | 0.02 | fast | 5.50 ms | 96.1% |
| `fix-invoice-vat-rounding` | synthetic | low | 1,509 (2f) | 10,046 | 1,136 | 24.7% | 100.0% (3/3) | 7/1/0 | 0.03 | fast | 4.87 ms | 95.5% |
| `add-idempotency-ttl-jitter` | synthetic | medium | 3,099 (4f) | 10,046 | 1,013 | 67.3% | 100.0% (3/3) | 6/1/0 | 0.03 | fast | 4.74 ms | 98.0% |
| `add-rbac-wildcard-middleware` | synthetic | medium | 3,074 (4f) | 10,046 | 2,129 | 30.7% | 100.0% (4/4) | 17/1/0 | 0.71 | frontier | 6.74 ms | 30.7% |
| `refactor-partial-refund-cascade` | synthetic | high | 5,553 (6f) | 10,046 | 2,367 | 57.4% | 100.0% (4/4) | 6/4/0 | 0.58 | frontier | 6.00 ms | 57.4% |
| `refactor-webhook-replay-fulfillment` | synthetic | high | 5,553 (6f) | 10,046 | 2,281 | 58.9% | 100.0% (4/4) | 11/4/1 | 0.97 | frontier | 6.71 ms | 58.9% |
| `refactor-multi-currency-checkout` | synthetic | high | 3,919 (4f) | 10,046 | 2,370 | 39.5% | 100.0% (5/5) | 10/2/0 | 1.00 | frontier | 7.80 ms | 39.5% |
| `real-tokenizer-fallback` | real-repo | low | 38,921 (10f) | 2,47,741 | 424 | 98.9% | 100.0% (2/2) | 2/0/0 | 0.00 | fast | 46.76 ms | 99.9% |
| `real-pagerank-packer-tiers` | real-repo | high | 47,103 (17f) | 2,47,741 | 2,476 | 94.7% | 100.0% (4/4) | 8/2/1 | 0.65 | frontier | 39.96 ms | 94.7% |

## Methodology & Key Engineering Observations

1. **Exact Tokenization:** All token counts use `cl100k_base` via `js-tiktoken` (`countTokens` exported by `@ctx-compile/compiler`).
2. **Baseline A (Naive Full-File Agent):** Simulates a realistic coding agent running IDF-weighted grep over source files, opening matching whole files (2–5 files), plus direct 1-hop local imports of those files to inspect types/errors.
3. **Baseline B (Full Repo Dump):** Concatenates all indexed TypeScript and Python source files in the target workspace.
4. **Context Compiler (`@ctx-compile/compiler`):** Parses ASTs via `web-tree-sitter` (TypeScript + Python), builds call/type/import/git-cochange edges, ranks symbols with Personalized PageRank, and packs 3-tier packets (Tier 1 Full Body -> Tier 2 Signature -> Tier 3 Type Stub) at budgets of 1,500 / 2,500 / 4,000 tokens.
5. **Tier-1 Edit-Surface Complexity Routing:** Computes complexity (`0..1`, threshold `0.55`) over the Tier-1 full-body edit surface (`t1Files`, `t1CrossFileHops`, `t1Edges`, `t1Tokens`) plus architectural prompt signals. Measuring complexity on the Tier-1 edit surface (rather than counting low-score Tier-3 budget-padding stubs) prevents isolated single-file bugfixes from falsely escalating to Frontier at generous token budgets.
6. **Core Symbol Recall:** Counts an expected symbol as recalled when present directly in the compiled packet OR when its enclosing class is included in full Tier-1 source code containing that method.

### Reproduce Locally

```bash
node benchmarks/run.mjs
```
