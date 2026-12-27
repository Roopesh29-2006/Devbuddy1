# CTX//COMPILE

**AST-Driven Context Compiler & Confidence-Gated Adaptive LLM Router for AI Coding Agents**

AI coding agents burn most of their token budget reading entire files and sending trivial edits to expensive frontier models. **CTX//COMPILE** replaces naive whole-file reads with a real-time context compiler that [picks functions](#how-the-code-is-chosen) by the words of the request, the call graph and the git history, pairs it with a **Complexity-Aware Adaptive Router**, and verifies fast-model code output with a **Tree-sitter Syntax Gate** that automatically escalates to a frontier model if any AST syntax error is detected.

---

## Architecture

```mermaid
flowchart LR
    Repo["Local Repo or Public GitHub URL"] --> AST["Tree-sitter AST Parser + Incremental Cache + File Watcher"]
    Repo --> Git["Git Co-Change Miner"]
    AST --> Graph["Symbol Dependency Graph (calls, imports, types, co-change)"]
    Git --> Graph
    Task["Coding Task + Token Budget"] --> PPR["Ranking: words, file, call links, git history"]
    Graph --> PPR
    PPR --> Packer["3-Tier Context Packer (T1 Full Body -> T2 Signature -> T3 Type Stub)"]
    Packer --> Router["Complexity Pre-Router (< 0.55 Fast | >= 0.55 Frontier)"]
    Router -->|Low Complexity| Fast["Fast Model ($0.15/1M)"]
    Router -->|High Complexity| Frontier["Frontier Model ($2.50/1M)"]
    Fast --> Gate["Tree-sitter Syntax Gate"]
    Gate -->|AST Valid| Out["Verified Response + SQLite FinOps Telemetry"]
    Gate -->|AST Error| Escalate["Auto-Escalate to Frontier"]
    Escalate --> Frontier
    Frontier --> Out
```

---

## Verified Benchmark Results

Reproducible via `npm run benchmark` (`node benchmarks/run.mjs`) across **10 realistic coding tasks** spanning both a 12-file polyglot TypeScript/Python microservice fixture (`benchmarks/fixtures`, 10,046 tokens) and the live `COMPILER_FOR_AI` monorepo (`packages/`, 247,741 tokens). Full breakdown in [benchmarks/REPORT.md](benchmarks/REPORT.md).

Measured next to rtk, ccusage and the same agent without CTXbuddy, including where they do better: [benchmarks/COMPARISON.md](benchmarks/COMPARISON.md). In three real tasks the agent solved the same with 8% fewer tokens, so do not expect the savings of the table below for a whole chat. In a replay of one person's chats in six projects, [switching off what a project never uses](#where-the-tokens-go-and-what-ctxbuddy-takes-out) would have taken out another 14 to 63% of all tokens sent.

Pricing model: Frontier = **$2.50 / 1M input tokens** (Baselines A & B, and compiled tasks with `complexity >= 0.55`); Fast = **$0.15 / 1M input tokens** (compiled tasks with `complexity < 0.55`).

| Strategy / Budget | Avg Tokens | Token Red. vs Naive (A) | Token Red. vs Full (B) | Core Symbol Recall | Avg Latency | Fast / Frontier | $/1K Turns (+ Router) | Cost Red. vs A | Cost Red. vs B |
| --- | ---: | ---: | ---: | ---: | ---: | :---: | ---: | ---: | ---: |
| Baseline B — Full Repo Dump | 57,585 | — | 0.0% | 100.0% | — | 0 / 10 | $143.96 | — | 0.0% |
| Baseline A — Naive Full-File Agent | 11,171 | 0.0% | 80.6% | 100.0% | — | 0 / 10 | $27.93 | 0.0% | 80.6% |
| **Compiler @ 1,500 tok + Router** | **1,179** | **89.4%** | **98.0%** | **100.0%** (35/35) | 17.52 ms | 7 / 3 | **$1.18** | **95.8%** | **99.2%** |
| **Compiler @ 2,500 tok + Router** | **1,614** | **85.6%** | **97.2%** | **100.0%** (35/35) | 14.10 ms | 5 / 5 | **$2.97** | **89.4%** | **97.9%** |
| **Compiler @ 4,000 tok + Router** | **2,081** | **81.4%** | **96.4%** | **100.0%** (35/35) | 13.52 ms | 5 / 5 | **$4.14** | **85.2%** | **97.1%** |

This table is from before the [current way of choosing code](#how-the-code-is-chosen). Run again on 2026-12-24 with it, the ten tasks got 35 of 35 needed symbols at every budget; one task was changed, because it named a function that no longer exists.

---

## 30-Second Quickstart

**Requirements:** Node.js `>= 22` (uses built-in `node:sqlite` for SaaS persistence)

```bash
# 1. Install workspace + web dashboard dependencies
npm install
npm install --prefix apps/web

# 2. Build all packages and the web dashboard
npm run build:all

# 3. Start the Router API (port 4100 + live file watcher) and Web Dashboard (port 5173)
npm run dev
```

Open **http://localhost:5173** in your browser.

Useful scripts:
- `npm test` — run unit tests across `compiler`, `mcp-server`, `router`, and `pr-bot`
- `npm run benchmark` — run the full before-vs-after benchmark suite and regenerate `benchmarks/REPORT.md`
- `npm run init:mcp` — auto-register `ctx-compile` in Antigravity, Cursor, and Claude Code MCP configs
- `npm run pr-bot -- --repo . --changed packages/compiler/src/packer.ts,packages/compiler/src/graph.ts` — run PR blast-radius analysis locally

---

## 3 Ways to Use CTX//COMPILE

### 1. Interactive Web Dashboard (`http://localhost:5173`)
- **Home:** The landing page. Its first screen and the CTXbuddy scene show one real compiler run on this repository; record it again with `node apps/web/scripts/landing-data.mjs`. The DevBuddy scene shows recorded requests to a demo shop (`apps/web/scripts/landing-proof.mjs`) and the verdicts of `prove_fix`.
- **Simple (default):** Point at any local folder or public GitHub URL, describe your task in plain English, pick Quick (1,500) / Balanced (3,000) / Deep (6,000) context size, and copy a ready-to-paste prompt or run a live AI safety check.
- **Compare:** Side-by-side **Without vs. With CTX//COMPILE** execution showing exact token savings, cost savings, latency speedup, and Tree-sitter syntax gate escalation.
- **Pro view:** Interactive React Flow AST dependency graph (Tier 1/2/3 color-coded nodes, Focus Core / Fit All, MiniMap, live symbol expansion), 4-stage pipeline trace, and FinOps telemetry dashboard.
- **Workspaces:** Manage multi-tenant SaaS workspaces (`free` / `pro` / `team`), track monthly token quotas, mint scoped `ctx_live_...` proxy API keys (shown once, stored as SHA-256 hashes), and revoke keys instantly.
- **Runtime AI Provider Keys:** Click **AI: simulated** in the header to configure **Gemini**, **OpenAI**, **Groq**, **Ollama (local keyless)**, or any **Custom** OpenAI-compatible endpoint in memory (raw API keys are never written to disk).

### 2. Automatic MCP Server for Coding Agents
Auto-configure Antigravity, Cursor, and Claude Code in one command (creates `.bak` backups before touching existing files):

```bash
# Preview changes safely without modifying files
node packages/mcp-server/dist/cli.js init --dry-run

# Register ctx-compile across supported agents (or pass --target antigravity|cursor|claude)
npm run init:mcp
```

Code tools: `compile_context`, `expand_symbols`, `file_outline`, `find_symbol`, `find_references`, `edit_symbol`, `rename_symbol`, `route_step` and `inspect_graph`. TypeScript, JavaScript, Python, Java, Go, Rust, C#, PHP, Ruby, Kotlin, Swift, C and C++ are indexed; paths in the root `.gitignore` are left out (`!path` in `.ctxignore` brings one back).

#### Claude Code: set up one project
```bash
node packages/mcp-server/dist/cli.js setup <project folder>      # add --dry-run to preview
node packages/mcp-server/dist/cli.js doctor <project folder>     # checks everything, with the fix for each problem
node packages/mcp-server/dist/cli.js dashboard <project folder>  # tokens, cost and performance of that project
```

`setup` writes only inside that project: `.mcp.json`, a rule block in `CLAUDE.md`, four subagents in `.claude/agents/`, a [panel](#panel-inside-claude) in `.claude/skills/ctx-panel/`, hooks and a [status line](#status-line) in `.claude/settings.local.json` (leave them out with `--no-panel`, `--no-hooks` and `--no-statusline`), and `devbuddy.yml` for the performance tools if there is none.

| When | What happens |
|---|---|
| You send a prompt | A hook adds a hint of about 100 tokens: step, model size, effort, and the likely code. Silent while the project has no code. |
| Claude explores code | `compile_context` returns the relevant symbols instead of whole files. |
| Claude edits a whole function | `edit_symbol` takes only the new code and refuses it if the file would stop parsing. It also deletes a function by name, unless something still uses it. |
| Claude renames something | `rename_symbol` changes the definition, imports and uses in all files (JavaScript, TypeScript, Python), or nothing if a same-named thing makes it unsafe. |
| A test, build, lint, install, search, file list, container list or log command prints a lot | Passing tests, progress, library frames and repeated lines are dropped; errors are kept; the full text is saved in `~/.ctx-compile/output`. In a script of several commands, search matches are grouped by file, paths by folder, `ls -l` columns are dropped and very long data lines are cut; source code stays exact. Terraform, Pulumi, Ansible, Docker builds, apt, brew, make, rsync, downloads, ping, ps, kubectl, xcodebuild and swift have rules of their own. |
| A git, `gh` or `glab` command prints a lot | `status`, `log` and `diff` are shortened. After `commit`, `push`, `pull`, `merge`, `rebase` and the like, git's hints and the checks of hooks that passed go, and long hook output keeps its start, its end and every error line. `gh pr view`, `gh issue view` and `glab mr view` lose empty fields and hidden comments; `gh pr checks` names the checks that passed on one line and `gh run view` leaves out the steps that passed, while what failed stays in full; a CI log (`gh run view --log`, `glab ci trace`) loses the job, step and time in front of every line. JSON from `gh api`, `--json`, `docker inspect`, `kubectl -o json` and the cloud CLIs comes on one line; from `gh api` and `glab api` also without links to other API pages and internal ids. |
| One of your own commands prints a lot | Your [own filters](#your-own-output-filters) apply, before the built-in rules. |
| A step fails | `route_step` with `failures` moves one rung up. |

Model and effort per step (`packages/compiler/src/stepRouter.ts`):

| Rung | Subagent | Model | Effort | Starts here |
|---|---|---|---|---|
| 1 | `ctx-scout` | haiku | low | reading, searching |
| 2 | `ctx-builder` | the chat's own | the chat's own | ordinary edits |
| 3 | `ctx-builder-high` | the chat's own | high | finding causes, wide edits |
| 4 | `ctx-expert` | opus | high | plans |

An MCP server or hook cannot change the model of the chat you are in; the switch happens when Claude gives a step to one of these subagents. Only searching goes to a smaller model; code is written by the model you chose for the chat. The proxy below switches the model itself, and sends `reasoning_effort` to Gemini 2.5 and later.

The test hook changes `npm test` into `ctx-compile run -- npm test`, so Claude Code may ask for permission once more. `run` accepts only plain test, build, lint and type-check commands, `gh pr checks`, and the commands of your own filters that have `wrap`. Allowing `ctx-compile run` in Claude Code's permissions allows all of these.

`node packages/mcp-server/dist/cli.js report --repo <project folder>` shows tokens saved on command output, outputs that could have been shortened but were not, and tokens and cost per day, model and chat, with helper agents apart, from Claude Code's own logs. `--by week`, `--by month` and `--by window` (the 5-hour windows of Claude plans, all projects) group it differently, and `--json` prints the data. Costs use API list prices; put your own in `~/.ctx-compile/prices.json`. What your own filters would have removed counts as well. The dashboard shows the same, and also today, the last hour and the current 5-hour window for all projects.

#### Where the tokens go, and what CTXbuddy takes out
An agent sends the whole chat again with every request. So text that is there from the start costs the most, and it is easy to miss: the names, instructions and skills of every connected connector and plugin.

```bash
node packages/mcp-server/dist/cli.js audit <project folder>          # what your own chats spent tokens on, and what CTXbuddy would have taken out
node packages/mcp-server/dist/cli.js slim <project folder>           # connectors and plugins this project never used; --apply switches them off here only, --undo takes it back
node packages/mcp-server/dist/cli.js prove <project folder> --commit <a commit with tests> --check "npm test"   # the same task without and with CTXbuddy, by your own Claude
```

- **`audit`** replays Claude Code's logs of the last 30 days (`--days`), on your computer only. The size of every request is the exact number from the log. How a request splits up is counted with another tokenizer and scaled to the exact size of the chat's first request.
- **`slim`** names a connector or plugin when no chat of this project used it in that time, or when the same tools are there twice. `--more` adds Claude Code's own tools that were never used, such as the second shell on Windows. It writes only to the project's `.claude/settings.local.json` and needs `--apply`. After your next chat, run it again: it then shows the measured size before and after. Of a connector that belongs to the Claude app itself, the tool names go and its short instructions may stay.
- **`prove`** copies the project to the temp folder several times, gives each copy the same task, and lets your check decide what is right. With `--commit`, Claude starts from the version before that commit and never sees its tests. Code works out the verdict: SAVES TOKENS, NO CLEAR DIFFERENCE, COSTS MORE, WORSE RESULT or NOT PROVEN. It uses your own Claude plan or credit, so it starts only with `--yes`.
- While you work, a hook leaves out lines that a chat already shows, for example of a file printed twice, and says where they are. Results of tests are never left out this way, a helper agent has a memory of its own, `/compact` clears it, and when Claude makes the same call again it gets everything. Stored are only hashes of the lines and which call showed them, for three days.

Measured results, with their limits: [benchmarks/COMPARISON.md](benchmarks/COMPARISON.md).

#### How the code is chosen
Every function, method, class and page gets four scores from 0 to 1 (`packages/compiler/src/rank.ts`):

| Score | Weight | What it looks at |
|---|---|---|
| Words | 1 | The words of the request in the function: whole words (`orders` also finds `order`), rare words count much more, a word that the request repeats counts a little more, the parts of one name (`DevBuddy`) count as one word, a word in the function's name counts three times, long functions get no advantage. |
| File | 1 | The same for the whole file. |
| Links | 0.5 | What the matching functions call, and what calls them (PageRank over the call graph). |
| History | 0.5 | Files that earlier commits with a similar message changed. |

Test files count for a third unless the request is about a failing test. Code in `src/main` is never a test, whatever its name. The packet is then filled in this order until the token budget is used:

1. The function or page that the request names, or else the best match.
2. Everything else the request names.
3. What the first one calls.
4. The best of the rest. No piece takes more than a quarter of the budget, and a large class comes as an outline: its fields, and the first line of each method with its line numbers.
5. A short list of other likely places, with file, name and line, for Claude to read itself.

Each piece says why it is there (`named in the request`, `called by findOrders`, `matches order, total`). A packet is a start and not a limit: the rules that `setup` writes tell Claude to read any file it leaves out, and to read a function in full before changing it.

#### Panel inside Claude
`setup` adds one slim line above Claude Code's message box (terminal, desktop app and VS Code). It loads once you have trusted the folder.

- **Tokens of this chat:** used, saved by CTX, and left until the chat's window is full.
- **Claude's limits:** how much of your plan's 5-hour and weekly limit is used, as in Claude's own usage box. In a terminal or VS Code these are the numbers from the chat's last answer.
- **Claude's memory of this chat:** after about an hour without a message (five minutes with some accounts), the next message sends the whole chat again at the full price. For a chat above 50k tokens the line shows the last 15 minutes, and after them how much the next message sends again. For a new topic, a new chat is then cheaper.
- **Details:** in the desktop app, point at a number. The *Details* button or `/ctx` unfolds the line: reset times and whether the limits last at this pace, the cost of the chat (an estimate at API prices), each piece of the last packet with the reason for it, and the files Claude opened afterwards and whether CTX had sent them.

It updates after every answer, every minute, and during long answers. The limits need a Claude subscription. "Saved" compares with sending the same files whole and the command output in full. The panel only reads; it changes nothing that Claude sees.

#### Your own output filters
For commands of your own, such as a deploy script, write rules in one of two files:

- `~/.ctx-compile/filters.yml`: yours, for every project.
- `.ctxfilters.yml` at the top of a repository, to share with the code. It came with somebody's code, so it is used only after you have read it and allowed exactly that text with `filters trust` (below). After any change it needs your trust again.

```yaml
filters:
  deploy:
    command: '^npm run deploy\b'       # which commands; patterns go in single quotes
    drop: ['^uploading ', '^\s*$']     # lines to leave out; error lines stay unless named here
    tests:
      - input: |
          uploading a.js
          live at https://shop.example
        expect: live at https://shop.example
```

| Field | What it does |
|---|---|
| `command`, `except` | The commands it is for, tested on each command of a script. `/.../i` ignores case. |
| `drop`, `keep` | Lines to leave out, or the only lines to keep besides those that report an error. |
| `replace` | Entries `{pattern, with}` that change text in every line. |
| `instead` | Entries `{pattern, show, unless}`: when a line matches `pattern` and none matches `unless`, Claude reads only `show`. |
| `headings` | Lines that go when nothing is left under them. |
| `head`, `tail`, `max_line` | How many lines to show from the start and the end (error lines between them stay), and how long a line may be. |
| `empty` | What to show when nothing is left. |
| `anywhere` | Also when the command is part of a longer script; then the patterns must not match other commands' lines. |
| `quiet` | No note on where the full output is. |
| `raw` | Never touch this command's output. |
| `wrap` | Run the command through `ctx-compile run`, so that the output of a failing run is shortened too. Only in your own file. |
| `tests` | Entries `{input, expect}`, checked by `filters`. |

A filter with the name of a built-in one (`terraform`, `pulumi`, `ansible`, `docker`, `apt`, `brew`, `packages`, `make`, `rsync`, `download`, `ping`, `ps`, `kubectl`, `xcodebuild`, `swift`) changes only the fields it gives. If both files have a filter for a command, the project's shortens its output, but `raw` and `wrap` in yours still count. A mistake switches off only that filter.

```bash
node packages/mcp-server/dist/cli.js filters <project folder>        # the files, their filters, test results and mistakes
node packages/mcp-server/dist/cli.js filters trust <project folder>  # shows the project's file, then allows exactly this text
# in the project folder: what Claude would read
npm run deploy 2>&1 | node <ctxbuddy>/packages/mcp-server/dist/cli.js filters try -- npm run deploy
```

`doctor` warns about a file with mistakes or failing tests, and about a project's file that is not trusted.

Filters save tokens; don't use them to keep a secret from Claude. Claude Code shows the output of a failing command unchanged unless the filter has `wrap`, and whenever lines were left out, the full output is saved in `~/.ctx-compile/output`.

#### Status line
`setup` also gives Claude Code a status line, unless you have one of your own: in the project's `.claude/settings.local.json` or `.claude/settings.json`, or in `~/.claude/settings.json`. Yours stays, and one that an earlier `setup` added goes, so that it does not hide yours. `--no-statusline` leaves it out, or takes it away.

```
Opus 5.5 high | context 84k (42%) | chat $1.23 | 5h $8.40, 61% used, full about 14:10, resets 15:00 | week 83%, resets Thu 10:00 | today $14.20 | last hour $3.20 | saved 12k
```

| Part | What it shows |
|---|---|
| `model` | Model, effort and fast mode of this chat. |
| `context` | Tokens in the context window, and how full it is: green below 50%, yellow below 80%, then red. |
| `chat` | What this chat has cost so far, as Claude Code counts it. |
| `window` | The current 5-hour window: its cost from the logs; on a Claude plan also how much of the limit is used and when it resets, and, in red, when it will be used up at this pace before the reset. Without a plan the window is worked out from the logs, as ccusage does. |
| `week` | How much of a plan's 7-day limit is used; from 80% on also when it resets. |
| `today`, `hour` | The cost since midnight and in the last hour, in all projects. |
| `saved` | Tokens CTXbuddy removed from command output today. |

Costs from Claude Code's logs use API list prices, like `report`; a `+` means that a model has no price. Each run reads only what was added to the logs since the run before, and `setup` reads the older ones ahead. A narrow window gets shorter parts first, then fewer. To choose and order the parts, add `--show model,context,today` to its command in `.claude/settings.local.json` (`setup` keeps it); `NO_COLOR` turns colours off. Claude Code documents the status line for its terminal app; the desktop app may not show it, but the dashboard has the same numbers.

#### Performance tools
`sustain`, `diagnose` and `prove_fix` run [DevBuddy](PRODUCT_CONTEXT.md) on this machine; its jars must be built in a `devbuddy` folder next to this one. They send load to the app, so a person must allow it first: `node packages/mcp-server/dist/cli.js approve --repo <project folder> --endpoint "*" --hours 2`.

| Tool | What it does |
|---|---|
| `sustain` | "Can this page handle 10,000 users?" Builds and starts the app, warms it up, sends that traffic twice and answers CAN, CANNOT or NOT KNOWN, with the likely cause. GET pages only. |
| `diagnose` | Loads the pages in `devbuddy.yml` and reports p95 per level. On Node, and on Python 3.12+ with Flask, Starlette or FastAPI, it then repeats a few requests with timing on and names the slow function and line. For other stacks it reads the code and says the cause was not measured. |
| `prove_fix` | Needs only the project, the endpoint and the branch with the fix, all committed. "Before" is the open commit; when the fix branch itself is open, it is the commit where that branch left `main`. It starts both versions in separate copies, compares load results, answers and tests, and code gives the verdict: `PROVEN`, `IMPROVED`, `NO REAL CHANGE`, `WORSE` or `BROKE SOMETHING`. |
| `job_status` | Waits for a run and returns the result. |

#### SafeBuddy: security
SafeBuddy attacks a copy of the project's own app on this computer, gives each proven hole to Claude, and repeats the attack to prove the fix. Today it checks access (login, owner, admin, own role), leaked keys, old libraries, headers, cookies, other websites, exposed files, logs, prices, payment messages, private data in the test database and the rights of its user. In Claude: *"Use SafeBuddy on this project."* For a website address it does a light check without attacks: `ctx-compile safebuddy site <address>`. The dashboard shows the results, and [a check for GitHub](docs/SAFEBUDDY.md#on-a-pull-request) blocks pull requests that open a proven hole. What it needs, what it does not check and its safety rules: [docs/SAFEBUDDY.md](docs/SAFEBUDDY.md).

You can also compile context directly from the CLI:

```bash
node packages/mcp-server/dist/cli.js --repo . --task "Refactor PageRank packer tiers" --budget 2500
```

### 3. OpenAI-Compatible Adaptive Proxy (`http://localhost:4100/v1`)
Point any OpenAI SDK, IDE extension, or agent framework to `http://localhost:4100/v1`:

```bash
curl http://localhost:4100/v1/chat/completions \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer ctx_live_<YOUR_WORKSPACE_KEY>" \
  -d '{
    "model": "auto",
    "messages": [{"role": "user", "content": "Explain how ContextCompiler ranks symbols"}],
    "ctx_compile": { "tokenBudget": 2500 }
  }'
```

Responses return standard OpenAI `chat.completion` JSON augmented with `x_ctx_compile` metadata (compiled token savings, routing decision, and Tree-sitter syntax gate verification).

---

## SaaS Workspaces, GitHub PR Bot & Production Deployment

### Multi-Tenant Workspaces & Scoped `ctx_live_...` API Keys
- Powered by Node 22 built-in `node:sqlite` (`CTX_DB_PATH`, defaulting to `.ctx-compile/saas.sqlite`) with zero external database setup.
- Every proxy key (`ctx_live_...`) is returned **once** at creation and stored strictly as a **SHA-256 hash**; revoked or invalid keys receive HTTP `401`.
- Set `REQUIRE_API_KEY=1` in production to enforce `ctx_live_...` authentication on `/v1/chat/completions`, automatically attributing telemetry runs to the key's workspace.

### GitHub PR Blast-Radius Bot (`@ctx-compile/pr-bot`)
Run locally against any diff or explicit file list:

```bash
npm run pr-bot -- --repo . --changed packages/compiler/src/packer.ts,packages/compiler/src/graph.ts
```

Or enable automated Pull Request comments via [.github/workflows/ctx-pr-bot.yml](.github/workflows/ctx-pr-bot.yml) — on every PR open/sync, the bot computes AST blast radius (`LOW` / `MEDIUM` / `HIGH` risk, impacted symbols, cross-file hops, token & cost savings, recommended Fast/Frontier review model) and idempotently posts or updates a single PR comment (`<!-- ctx-compile-pr-bot -->`).

`ctx-pr-bot safebuddy --base origin/main` is the security check for pull requests. It ends with an error when the change opens a proven hole: [docs/SAFEBUDDY.md](docs/SAFEBUDDY.md#on-a-pull-request).

### Production Deployment (Docker, Render, Vercel)
- **Docker Compose (Full Stack):** Boot the Router API (port `4100`, persistent SQLite volume `ctx_data:/data`) + Web Dashboard (port `4173`):
  ```bash
  docker compose up --build
  ```
- **Render Blueprint ([render.yaml](render.yaml)):** Deploys the Dockerized Router API (`Dockerfile`) with a persistent disk mounted at `/data`, `CTX_DB_PATH=/data/saas.sqlite`, `REQUIRE_API_KEY=1`, and `/health` health checks.
- **Vercel ([apps/web/vercel.json](apps/web/vercel.json)):** Deploy `apps/web` as a Vite SPA pointing `VITE_API_URL` at your deployed Render/Docker Router URL.

---

## Monorepo Structure

```text
.
├── .github/workflows/
│   ├── tests.yml      # Build and all tests on Linux and Windows, on every push
│   └── ctx-pr-bot.yml # Blast-radius comment and security check on every pull request
├── packages/
│   ├── compiler/      # @ctx-compile/compiler — Tree-sitter AST parser, .ctxignore, incremental cache, RepoWatcher, ranking, packer
│   ├── mcp-server/    # @ctx-compile/mcp-server — MCP stdio server, CLI compiler, and `ctx-compile init` auto-installer
│   ├── router/        # @ctx-compile/router — SQLite SaaS store, scoped API keys, complexity router, Tree-sitter syntax gate, GitHub loader, OpenAI proxy
│   └── pr-bot/        # @ctx-compile/pr-bot — PR diff blast-radius analyzer, SafeBuddy's check for pull requests, and idempotent GitHub comment poster
├── apps/
│   └── web/           # React 19 + Vite + Tailwind + React Flow dashboard (Simple, Compare, Pro, Workspaces, Connect Agent) + vercel.json
├── examples/          # Practice apps with planted holes that test SafeBuddy
├── benchmarks/        # Synthetic TS/Python microservice fixtures, 10-task benchmark suite, REPORT.md & results.json
├── scripts/
│   └── dev.mjs        # One-command full-stack launcher (`npm run dev` / `node scripts/dev.mjs --check`)
├── Dockerfile         # Node 22 Alpine Router API image with /health check & /data SQLite path
├── docker-compose.yml # Full-stack Router + Web Compose setup
└── render.yaml        # Render Blueprint with persistent /data disk & REQUIRE_API_KEY=1
```

---

## Router HTTP API Reference (`http://localhost:4100`)

The server answers this computer only. Other websites are refused, and other computers need a token: see [Who may use the server](DEPLOY.md#who-may-use-the-server).

| Method | Endpoint | Description |
| --- | --- | --- |
| `GET` | `/health` | Server health, version, uptime, and live `RepoWatcher` status |
| `GET` | `/api/watch` | Live incremental file watcher status (`watching`, `reindexCount`, `lastChangedFile`, `lastReindexMs`) |
| `GET` | `/api/workspaces` | List SaaS workspaces with aggregate token savings, cost savings, and active key counts |
| `POST` | `/api/workspaces` | Create a new workspace (`{ name, plan: "free" \| "pro" \| "team" }`) |
| `GET` | `/api/workspaces/:id/keys` | List scoped API keys for a workspace (prefixes & metadata only; never exposes secrets) |
| `POST` | `/api/workspaces/:id/keys` | Mint a new `ctx_live_...` API key (returns one-time `secret` + `key` record) |
| `DELETE` | `/api/workspaces/:id/keys/:keyId` | Revoke a workspace API key immediately |
| `GET` | `/api/config` | Current runtime AI provider preset, models, masked API key, and `liveModeReady` flag |
| `POST` | `/api/config` | Update runtime provider (`gemini`, `openai`, `groq`, `ollama`, `custom`), models, or in-memory API key |
| `POST` | `/api/config/test` | Verify live connectivity and latency to the configured AI provider |
| `POST` | `/api/github/load` | Safely shallow-clone (`--depth 1`) and AST-index a public `https://github.com/<owner>/<repo>` URL |
| `POST` | `/api/compile` | Compile a context packet + graph snapshot for a task and token budget |
| `POST` | `/api/expand` | Expand any Tier-2 Signature or Tier-3 Type Stub symbol to full Tier-1 source code |
| `POST` | `/api/simulate-route` | Run the full 4-stage adaptive routing + Tree-sitter syntax gate pipeline (supports `forceSyntaxFailure: true`) |
| `POST` | `/api/compare` | Run side-by-side Baseline (raw files -> Frontier) vs. Compiled + Adaptive Router comparison |
| `GET` | `/api/telemetry` | Workspace-scoped (`?workspaceId=...&limit=50`) FinOps telemetry summary and recent run history |
| `POST` | `/v1/chat/completions` | Drop-in OpenAI-compatible endpoint with `ctx_live_...` auth, compilation, routing, and syntax verification |
