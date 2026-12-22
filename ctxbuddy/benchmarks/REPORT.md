# Context Compiler — Before vs. After Benchmark Report

> Generated automatically by `node benchmarks/run.mjs` on 2026-12-15T03:05:08.278Z (Node v22.16.0).

## Executive Summary

Evaluated **10 realistic coding tasks** across two codebases — a deterministic 12-file polyglot TypeScript/Python microservice fixture (`benchmarks/fixtures`) and the live `COMPILER_FOR_AI` monorepo (`packages/`) — comparing naive full-file agent reads (**Baseline A**) and full-repo context dumps (**Baseline B**) against **`@ctx-compile/compiler`** (Tree-sitter AST + Personalized PageRank 3-tier context packets) paired with **Complexity-Aware Adaptive Routing**.

### Headline Results @ 2,500-Token Budget

- **Token Reduction vs. Naive Full-File Agent (Baseline A):** **80.2%** weighted (`8,809` → `1,748` avg tokens/task)
- **Token Reduction vs. Full Repo Dump (Baseline B):** **92.9%** weighted (`24,689` → `1,748` avg tokens/task)
- **Core Symbol Recall @ 2500:** **94.3%** (33/35 ground-truth target symbols captured; **77.1%** in Tier-1 Full Body; **97.1%** @ 4,000 tokens)
- **Average Warm Compile Latency:** **12.93 ms**
- **Adaptive Routing Split:** **5/10 (50.0%)** routed to Fast ($0.15/1M) · **5/10** routed to Frontier ($2.50/1M) · **80.0%** alignment with expected task difficulty
- **Projected Dollar Cost Reduction (Compiler + Adaptive Router):**
  - vs. Baseline A (Naive Full-File Agent @ Frontier): **85.8%** (`$22.02` → `$3.14` per 1,000 agent turns; compiler token compression alone saves **80.2%**)
  - vs. Baseline B (Full Repo Dump @ Frontier): **94.9%** (`$61.72` → `$3.14` per 1,000 agent turns)

## Indexed Codebases

| Suite | Target Path | Files | AST Symbols | Graph Edges | Full Repo Tokens | Cold Index Time |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| synthetic-microservice | `benchmarks/fixtures` | 12 | 99 | 160 | 10,046 | 1966.72 ms |
| real-compiler-repo | `packages` | 33 | 292 | 727 | 83,263 | 1137.66 ms |

## Budget Sweep Comparison (All 10 Tasks)

Pricing model: Frontier = **$2.50 / 1M input tokens** (used for Baselines A & B, and for compiled tasks with `complexity >= 0.55`); Fast = **$0.15 / 1M input tokens** (for compiled tasks with `complexity < 0.55`).

| Strategy / Budget | Avg Tokens | Token Red. vs Naive (A) | Token Red. vs Full (B) | Core Symbol Recall | Avg Latency | Fast / Frontier | $/1K Turns (Compiler Only) | $/1K Turns (+ Router) | Cost Red. vs A | Cost Red. vs B |
| --- | ---: | ---: | ---: | ---: | ---: | :---: | ---: | ---: | ---: | ---: |
| Baseline B — Full Repo Dump | 24,689 | — | 0.0% | 100.0% | — | 0 / 10 | $61.72 | $61.72 | — | 0.0% |
| Baseline A — Naive Full-File Agent | 8,809 | 0.0% | 64.3% | 100.0% | — | 0 / 10 | $22.02 | $22.02 | 0.0% | 64.3% |
| **Compiler @ 1500 tok + Router** | **1,267** | **85.6%** | **94.9%** | **88.6%** (31/35) | 15.74 ms | 7 / 3 | $3.17 | **$1.24** | **94.4%** | **98.0%** |
| **Compiler @ 2500 tok + Router** | **1,748** | **80.2%** | **92.9%** | **94.3%** (33/35) | 12.93 ms | 5 / 5 | $4.37 | **$3.14** | **85.8%** | **94.9%** |
| **Compiler @ 4000 tok + Router** | **2,356** | **73.3%** | **90.5%** | **97.1%** (34/35) | 12.89 ms | 5 / 5 | $5.89 | **$4.65** | **78.9%** | **92.5%** |

## Suite Breakdown (@ 2,500-Token Budget)

| Suite | Tasks | Avg Naive (A) Tok | Avg Full (B) Tok | Avg Compiled Tok | Tok Red. vs A | Tok Red. vs B | Symbol Recall | Fast/Frnt | Cost Red. vs A | Cost Red. vs B |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | :---: | ---: | ---: |
| synthetic-microservice | 8 | 3,211 | 10,046 | 1,585 | 50.6% | 84.2% | 93.1% | 5/3 | 69.9% | 90.4% |
| real-compiler-repo | 2 | 31,203 | 83,263 | 2,403 | 92.3% | 97.1% | 100.0% | 0/2 | 92.3% | 97.1% |

## Per-Task Breakdown (Budget = 2,500 Tokens)

| Task ID | Suite | Diff | Baseline A (Naive) | Baseline B (Full) | Compiled Tok | Red. vs A | Recall | Tiers (T1/T2/T3) | Edit Cmplx | Route | Latency | Cost Red. vs A |
| --- | --- | --- | ---: | ---: | ---: | ---: | ---: | :---: | ---: | :---: | ---: | ---: |
| `fix-rate-limiter-retry` | synthetic | low | 1,469 (2f) | 10,046 | 916 | 37.6% | 100.0% (3/3) | 3/0/3 | 0.07 | fast | 13.18 ms | 96.3% |
| `fix-fraud-velocity-threshold` | synthetic | low | 1,509 (2f) | 10,046 | 897 | 40.6% | 100.0% (3/3) | 6/1/0 | 0.04 | fast | 12.17 ms | 96.4% |
| `fix-invoice-vat-rounding` | synthetic | low | 1,509 (2f) | 10,046 | 1,322 | 12.4% | 100.0% (3/3) | 6/5/5 | 0.06 | fast | 13.50 ms | 94.7% |
| `add-idempotency-ttl-jitter` | synthetic | medium | 3,099 (4f) | 10,046 | 881 | 71.6% | 100.0% (3/3) | 4/0/2 | 0.04 | fast | 10.55 ms | 98.3% |
| `add-rbac-wildcard-middleware` | synthetic | medium | 3,074 (4f) | 10,046 | 1,236 | 59.8% | 100.0% (4/4) | 6/8/8 | 0.37 | fast | 8.22 ms | 97.6% |
| `refactor-partial-refund-cascade` | synthetic | high | 5,553 (6f) | 10,046 | 2,462 | 55.7% | 75.0% (3/4) | 4/1/0 | 0.64 | frontier | 6.48 ms | 55.7% |
| `refactor-webhook-replay-fulfillment` | synthetic | high | 5,553 (6f) | 10,046 | 2,470 | 55.5% | 100.0% (4/4) | 6/4/1 | 0.77 | frontier | 7.96 ms | 55.5% |
| `refactor-multi-currency-checkout` | synthetic | high | 3,919 (4f) | 10,046 | 2,492 | 36.4% | 80.0% (4/5) | 5/1/1 | 0.73 | frontier | 7.58 ms | 36.4% |
| `real-tokenizer-fallback` | real-repo | low | 37,457 (10f) | 83,263 | 2,352 | 93.7% | 100.0% (2/2) | 7/14/3 | 0.70 | frontier | 21.84 ms | 93.7% |
| `real-pagerank-packer-tiers` | real-repo | high | 24,949 (10f) | 83,263 | 2,454 | 90.2% | 100.0% (4/4) | 4/2/1 | 0.68 | frontier | 27.77 ms | 90.2% |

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
