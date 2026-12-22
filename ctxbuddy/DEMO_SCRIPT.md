# CTX//COMPILE — 2-Minute Hackathon & Resume Demo Script

> **Goal:** Prove in 120 seconds that CTX//COMPILE cuts real coding-agent token waste by **53.9%–89.7%**, speeds up agent turns by **1.85x**, and mathematically verifies Fast-model code quality with Tree-sitter AST gates + Shadow Parity Calibration.

---

## Pre-Demo Setup (30 seconds before presenting)

```bash
npm run build:all
npm run dev
```

Open **http://localhost:5173** and confirm **`LIVE API`** + **`Auto-Sync`** are green in the top bar.

---

## 0:00 – 0:20 | The Hook (Problem & Architecture)

**Say:**
> "Every time an AI coding agent answers a question or fixes a bug, it runs shell greps, reads entire 1,000-line files, and sends simple fixes to a $2.50/1M frontier model.
>
> **CTX//COMPILE** is an **AST-Driven Context Compiler and Confidence-Gated Adaptive LLM Router**. Instead of dumping raw files into prompts, it parses TypeScript and Python with **Tree-sitter**, links call graphs, type references, git co-changes, and even cross-stack `fetch("/api/...")` calls to FastAPI/Express sub-routers, ranks symbols with **Personalized PageRank**, and packs a 3-tier packet: **Tier 1 Full Body / Smart Skeleton → Tier 2 Signature → Tier 3 Type Stub**."

---

## 0:20 – 0:50 | Real-World Proof (Live Antigravity A/B + Benchmark Suite)

**Show:** [`benchmarks/ANTIGRAVITY_AB_REPORT.md`](benchmarks/ANTIGRAVITY_AB_REPORT.md) and [`benchmarks/REPORT.md`](benchmarks/REPORT.md).

**Say:**
> "We didn't just test synthetic toys — we ran a live A/B test inside Antigravity on a real production full-stack repo (`PlatinumLLMV1`, `ChatbotPopup` feature) with our MCP server wired via `npm run init:mcp`:
> - **53.9% fewer uncached input tokens** (`86,784 → 40,016`)
> - **1.85x wall-clock speedup** (`105.5s → 57.0s`)
> - **35.8% lower real API cost** (`$0.4031 → $0.2588`) — with **0 shell greps** vs. 4–6 shell calls in baseline.
>
> And across our reproducible 10-task benchmark suite (`npm run benchmark`) at a 2,500-token budget:
> - **80.2% token reduction vs. Naive Full-File Agent** (`8,809 → 1,748` avg tokens) and **92.9% vs. Full Repo Dump**
> - **94.3% core symbol recall** (33/35 ground-truth symbols; **97.1%** at 4,000 tokens)
> - **85.8% projected dollar cost reduction** (`$22.02 → $3.14` per 1,000 turns; **94.9%** vs. Full Repo) when paired with complexity routing."

---

## 0:50 – 1:30 | Live Demo: Compare Mode + Tree-sitter Auto-Escalation

**Click:** Switch to **Compare** tab (optionally point Project Folder at `PlatinumLLMV1` or keep the current workspace / load a public GitHub URL).

1. Select a task (e.g., *"Explain how the backend API and LLM engine connect to the frontend chatbot"* or *"Fix a bug in the context packer"*).
2. Toggle **"Inject Fast-Model Syntax Error"** ON (`forceSyntaxFailure: true`).
3. Click **"Run Side-by-Side Compare"**.

**Say:**
> "On the left is a standard coding agent reading raw files on a Frontier model. On the right is CTX//COMPILE:
> 1. It compresses context by **70–90%+** in milliseconds.
> 2. Our complexity router sends low-complexity tasks to the **$0.15/1M Fast model** first.
> 3. Here we injected a deliberate syntax bug into the Fast model's output — watch our **Tree-sitter Syntax Gate** catch the exact AST parse errors in milliseconds and **automatically escalate to Frontier** so broken code never reaches the developer."

**Optional quick click:** Flip to **Pro View** for 5 seconds to flash the live **React Flow AST Dependency Graph** (Tier 1 emerald, Tier 2 amber, Tier 3 sky) and click **Focus Core**.

---

## 1:30 – 2:00 | SaaS Workspaces, Shadow Parity Calibration & PR Bot

1. **Click `Pro View → FinOps Telemetry`** (top section: **Shadow Parity Calibration**):
   - Click **"Run Shadow Calibration Now"**.
   - **Say:** *"How do teams trust a cheaper model in production? Shadow Parity Calibration passively replays a configurable sample (e.g., 10%) of Fast-tier runs against Frontier and scores both AST validity and structural identifier parity — giving teams a live verified badge like `94%+ Parity at 88%+ Lower Cost`."*
2. **Click `Workspaces` tab:**
   - Show multi-tenant SQLite workspaces (`node:sqlite`), monthly token quota bar, one-time `ctx_live_...` proxy API keys (stored as SHA-256 hashes), and the GitHub PR Blast-Radius Bot (`npm run pr-bot` / `.github/workflows/ctx-pr-bot.yml`).
3. **Close:**
   - *"One command (`npm run init:mcp`) wires CTX//COMPILE into Antigravity, Cursor, or Claude Code; one Docker/Render blueprint deploys it as a multi-tenant OpenAI-compatible proxy (`http://localhost:4100/v1`)."*
