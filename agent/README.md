# DevBuddy agent — `chat` (Builds 2B-2a, 2B-2b-1, 2B-2b-2, 2B-2b-3, 2B-3, 2B-4, 2B-4b)

Ask a question about your app in plain words ("Can checkout handle 100 shoppers?") and DevBuddy
answers with measured numbers. It reads the code map and saved test runs freely, asks you before
every load test, and ends with a report in one of two shapes.

```
agent\mvnw.cmd -f agent\pom.xml package        (after runner\mvnw.cmd -f runner\pom.xml install)
java -jar agent\target\devbuddy-agent.jar chat --check [--model <name>]
java -jar agent\target\devbuddy-agent.jar chat --graph <g.rl> --base-url <url> [--body-file <f>] [--model <name>] [--target-p95-ms <n>]
        [--app-start "<command>" [--app-ready-path </path>] [--app-ready-log "<text>"] [--app-ready-timeout-s <n>]]
        [--test-cmd "<command>" [--test-timeout-s <n>]] [--ui [--ui-port <n>]]
java -jar agent\target\devbuddy-agent.jar chat --prove <branch-or-commit> --page "<page>" --graph <g.rl> --base-url <url>
        --app-start "<command>" [...the app options] [--test-cmd "<command>" [--test-timeout-s <n>]] [--body-file <f>] [--target-p95-ms <n>]
java -jar agent\target\devbuddy-agent.jar chat --resume <id> --graph <g.rl> --base-url <url> [--body-file <f>] [--model <name>] [--target-p95-ms <n>]
java -jar agent\target\devbuddy-agent.jar chat --list
```

**Run `chat --check` first, right after setting `GOOGLE_API_KEY`** (see "The API key" below).
- It makes one minimal real Gemini call: the agent's instruction, all nine tool declarations and
  "reply ok". No graph or app is needed (`--graph` is accepted and ignored), and nothing is saved.
- Before the call it checks every declaration against Gemini's rules locally (`DeclarationRules`).
- On success it prints exactly one line:
  `Gemini key, model gemini-3.5-flash-lite and DevBuddy's 9 tools: OK`.
- On failure it prints the same plain line and exits with the same code as a chat (see "When
  Gemini fails"). The key is never printed.

Add `--debug` to any chat or check to print the cause chain of a model failure, with stack frames,
to stderr. Every message is passed through `Redact`, so the key and absolute paths never appear.

- `--graph`: a code map written by the runner's `scan --graph` (the same `.rl` file `angio` uses).
- `--base-url`: the app on this machine. Only `localhost`, `127.0.0.1` or `[::1]` are accepted
  (the runner's loopback rule).
- `--body-file` (at most 64 KB): sent as the JSON body to every page that is not a GET (one body
  per chat in this build).
- `--model`: the Gemini model. Without it, `DEVBUDDY_MODEL`, else **`gemini-3.5-flash-lite`**.
- `--target-p95-ms <n>` (50-60000): the response-time target, "slowest 5% under n ms". Default
  **1000**. Saved in the chat file; `--resume` uses the saved one unless this option is given again.
- `--app-start "<command>"`: DevBuddy starts your app itself and stops it when the chat ends (see
  "DevBuddy starts your app" below). Without it nothing changes: you start the app, and experiments
  are unavailable. `--app-ready-path` (default `/`), `--app-ready-log "<text>"` and
  `--app-ready-timeout-s` (5-600, default 120) say when the app counts as ready.

**Full speed on Windows.** Windows runs programs without a window in an energy saving mode, which can
make a tested app several times slower. DevBuddy asks Windows not to do that to itself and to the
programs it starts (builds, tests, apps). Set `DEVBUDDY_FULL_SPEED=off` before starting DevBuddy to
turn it off; it is on by default. Every report says which it was, and saved results have a `fullSpeed`
field: `on`, `off`, `refused` (Windows said no) or `not Windows`. An app you started yourself is never
touched. Compare only times measured with the same setting; results without the field are older.

## Fresh tests only (2B-2b-2)

Every chat runs its own step-up of a page before any verdict or report about that page. Runs from
earlier chats are **history**:
- `list_runs` and `run_hotspots` mark every run with its `session` (the step-up it belongs to: the
  run id without `-users-NNN`), its local `date` and `fromThisChat` (true only for runs of this
  chat's `run_stepup` and `run_experiment` results, also after `--resume`), plus a `historyNote`.
- Numbers of runs from earlier chats are not in the ledger, so they never back a reply or a report.
- `submit_report` before any step-up of its page in this chat is refused: `Run a fresh step-up first
  (run_stepup); saved runs from earlier chats are history only.` (not a failed try).
- A claim citing a run of an earlier chat fails like an unbacked claim (one retry, then removed). So
  does a claim citing runs of two test sessions, except an experiment's baseline and experiment.
- The verdict line uses this chat's latest step-up of the page; an experiment's step-up never
  replaces it (the verdict is about the app as configured).
- When the person declines the test (or a report is refused for want of one) and no report is shown,
  the reply starts with `No fresh test, so no verdict.`; the last saved test may be mentioned only as
  history with its date.

## DevBuddy starts your app (`--app-start`)

- **Before anything is created**, the base URL's port must be free (a connect attempt); otherwise:
  `chat: the port of 127.0.0.1:8080 is already in use; stop that process first (or leave out
  --app-start and start your app yourself). Nothing was started.` (exit 6).
- At chat start: `DevBuddy will start your app with your --app-start command and stop it when this
  chat ends.`, then `Starting your app...` and `Your app is ready (23 s).` Ready means any HTTP
  answer from base URL + `--app-ready-path`, and (with `--app-ready-log`) a line containing that text
  in what **this start** wrote to the log (the log holds every start of the chat; until 28 Nov a later
  start, such as a proof's after copy or an experiment's restart, counted as ready on an earlier start's
  line while it was still getting ready). It is polled every 0.5 s until the timeout. If the app exits or is not ready
  in time, the chat says why and stops (exit 6).
- **The command** is split into words like a simple shell command (double quotes group words,
  backslashes stay), and no shell runs it, so pipes and redirections don't work. It runs as your user,
  from the current folder. **Placeholders**: `{pool_size}` is filled by DevBuddy for every start (the
  current pool size for normal starts and the restore, the experiment's value for the experiment).
- **Environment**: DevBuddy's own minus `GOOGLE_API_KEY`, `GEMINI_API_KEY` and every variable whose
  name contains KEY, SECRET, TOKEN or PASSWORD (any case): the app never sees them.
- **Output** goes to `<DevBuddy data folder>\apps\<chat id>-app.log` (not the repo, not the chat
  file). The chat shows only the start, ready and stop lines.
- **Stop**: at the end of the chat, after a failed question, and on Ctrl+C (a shutdown hook), with
  `Stopped your app.` The innermost processes (the server itself) are ended first, then the start
  command gets 20 s to clean up and exit by itself (start-demo then stops its Postgres container),
  then whatever is left is ended. Windows' console host is never ended first. Ctrl+C during an
  experiment stops the app with the experiment's value and says so; nothing was changed on disk.
- The chat file records only `app start command: set`, never the command, so `--resume` needs
  `--app-start` again.

**For the demo** (port 8080 and 55432 free; start-demo builds missing jars first, so give it time):

```
$g = "$env:LOCALAPPDATA\DevBuddy\graphs\quickcart-demo.rl"
java -jar agent\target\devbuddy-agent.jar chat --graph $g --base-url http://127.0.0.1:8080 `
    --body-file $env:LOCALAPPDATA\DevBuddy\body.json --model gemini-flash-lite-latest `
    --app-start "powershell -ExecutionPolicy Bypass -File tools\angio\start-demo.ps1 -Graph $g -Db postgres -Sample 0.1 -PoolSize {pool_size} -RunnerJar $PWD\runner\target\devbuddy-runner.jar" `
    --app-ready-log "demo data:" --app-ready-timeout-s 300 `
    --test-cmd "demo\quickcart-demo\mvnw.cmd -q -f demo\quickcart-demo\pom.xml test"
```

`-PoolSize {pool_size}` hands the pool size to start-demo as an app argument for that start only.
DevBuddy does not use the environment variable here, because start-demo sees a pool variable as
`poolEnvOverride` and the runs would then record the pool size as unknown. Without `-PoolSize`
start-demo passes the size the demo's own config sets (else HikariCP's default 10), so every run
records the pool size its start really got.

Keep `tools\angio\start-demo.ps1` **relative**: a fix proof starts each copy from the copy's folder, so
the copy's own script builds and runs the copy's own code. An absolute path to your checkout would
run your current code twice. `-RunnerJar` (absolute) lets each copy reuse your runner jar instead of
building the runner (about 3 min) before building the demo (about 40 s).

## Setting experiments (`run_experiment`)

The agent can test its own guess: "too few connections" or "too much work per request"?

**Allowed settings** (`settings.Settings`, owned by our code; tool names and texts stay neutral):

| Setting | Measurable | How it reaches the app | Current value | Allowed |
|---|---|---|---|---|
| `database connection pool size` | yes | the `{pool_size}` placeholder of `--app-start`; else, for a HikariCP pool, `SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE` for the experiment's start only; else refused: `DevBuddy does not know how to set the pool size for this app; add {pool_size} to your --app-start command.` | the map's pool size, else 10 (and the result says it was assumed) | 1..100 and at most 5x the current value |
| `request thread count` | no: `DevBuddy does not measure the server's request queue yet.` | | | |
| `request timeouts` | no: `timeouts change errors, not speed; DevBuddy cannot compare them yet.` | | | |

**`run_experiment(page, setting, value)`**, in this order, all in code:
1. Checks: DevBuddy started the app; the setting is on the list and measurable (otherwise its
   reason, which the agent relays); the value is allowed; the page has a fresh step-up in this chat
   (the **baseline**: its exact levels and seconds per level); the budget fits. The experiment costs
   one test and its measured time; restarts are shown but not counted.
2. Approval, every time: `Restart your app with database connection pool size = 50 (now 10), re-run
   the same test (25, 50 users, 20 s each, about 56 s), then restart it back to 10? [y/n]`. A no costs
   nothing.
3. The answer check on the running app (3 requests, the same body; see "Proving a fix"), then restart
   with the value and wait until ready. An app that does not start with it is restored and reported as
   a result (`the app did not start with database connection pool size = 50`).
4. The answer check again, then the same step-up, progress lines starting with `Experiment:`. If the
   answers differ, the result is INCONCLUSIVE: `Inconclusive: POST /orders answers changed (status 2xx
   -> 4xx) with database connection pool size = 50, so the two tests are not comparable.` (no finding).
5. **Always** (finally): restart with the value from before, `Restored database connection pool size
   = 10, app is ready.` If that fails, one loud line: `!!! DevBuddy could not restart your app with
   ... Start it yourself the way you normally do, then continue the chat.`, and no more experiments.
6. Baseline vs experiment (`experiment.Comparison`), per level, from the runs' hotspots: average ms,
   the wait for a connection (ms per request and share), database ms per request, everything else.
   Classified at the highest level both reached (thresholds in `Thresholds`):

| Classification | When |
|---|---|
| INCONCLUSIVE | the page's answers changed with the value (status class or fields), either run has no traced data at that level, or an error share >= 1% |
| NO_EFFECT (the pool is not the bottleneck) | the wait was already < 10% of the time, or fell by < 50% |
| QUEUE_MOVED (the work per request is the cause) | the wait fell by >= 50% and database time per request rose by >= 25% |
| CAPACITY (a bigger pool helps) | the wait fell by >= 50%, the average by >= 20%, and database time rose by < 25% |
| INCONCLUSIVE | otherwise |

The summary is code-written from the runs' numbers and always tells both sides, rounded for people:
the setting and its two values, the slowest 5% at the compared level before -> after ("improved",
"made ... worse" or "barely changed") and where it stands against the target after, database time
per request before -> after, and the connection wait's share before -> after. For example
(QUEUE_MOVED, the 27 Nov numbers): `A bigger pool (50 instead of 10) improved the slowest 5% at 100
users from 883 to 669 ms, still above your 500 ms target. Database time per request rose from 75 to
210 ms and the connection wait fell from 62% to 0% of the time, so the wait moved into the database.
More connections do not remove the work per request.` CAPACITY ends "so requests were waiting for
too few connections.", NO_EFFECT "so the pool is not the bottleneck.", and INCONCLUSIVE starts with
its reason. The result holds both runs' ids, the per-level comparison, the classification, the
summary, `restored` and the budget.

**Findings:** an experiment adds an `EXPERIMENT` finding about the pool (its evidence: the pool's wait
in both runs): CAPACITY "possible cause"; QUEUE_MOVED "not the cause (tested)" (the run's own
MANY_DB_CALLS stays the possible cause); NO_EFFECT "not the bottleneck (tested)".

## Proving a fix (`prove_fix`, `chat --prove`) (2B-3)

You (or your own AI coding tool) write the fix and commit it on a branch. DevBuddy never writes code
and never sends source code to Gemini; it only proves. In a chat: "test my fix on branch
fix/faster-orders". Without chatting: `chat --prove fix/faster-orders --page "POST /orders" ...`.

**Options.** `--test-cmd "<command>"` is your test command, run in each copy's folder (split like
`--app-start`, no shell; its text is never printed or saved; the AI never chooses or types it).
`--test-timeout-s` 30-3600, default 600. `--prove <branch-or-commit>` needs `--app-start` and
`--page`, reads no API key and never calls the model.

**Checks first** (each refusal costs nothing and creates nothing):
- DevBuddy started the app (`--app-start`); otherwise: `DevBuddy did not start your app (no
  --app-start), so it cannot start your copies. Start the chat with --app-start to prove a fix.`
- Your folder is clean (`git status --porcelain` empty, untracked files included): `Your folder has
  uncommitted changes; commit or stash them first, so 'before' is exactly what is running.`
- The ref is a plain branch or commit name (no option, no range), git knows it, and it is not your
  current commit.
- Your `--app-start` command can leave the setting placeholder out (see "Each copy's own settings").
- The budget has two tests and twice the step-up's time left (5 tests per chat, unchanged).

**The safe copies.** Only these git commands, preset in `proof.Git`: `rev-parse`, `status
--porcelain`, `diff --stat`, `diff --name-status`, `worktree add --detach`, `worktree remove --force`,
`worktree prune`. Never anything that switches, resets, commits, merges or pushes. Every command runs
with your git hooks off (`core.hooksPath` = an empty DevBuddy folder) and the filtered environment.
"Before" is your HEAD, "after" the ref, both detached under `<DevBuddy data folder>\worktrees\<chat
id>-before` and `-after`; they are removed afterwards (also after an error and on Ctrl+C), then
`worktree prune`. Printed paths are relative to the data folder.

**The question** (one, every time), with the checks on the change:
`Prove branch fix/faster-orders against your current code (abc1234)? 2 files changed (+14 -9).
DevBuddy will: run your tests on both, restart your app on each, check POST /orders answers, and run
the same test (10, 25, 50, 100 users, 20 s each) twice, about 3 min 24 s of testing plus builds and
starts. Your folder is not changed. [y/n]` Flags are shown, never blocking: build files, CI files and
config files (`application*.yml/properties`) changed, test files deleted (file names only). With
`--prove` the command is the consent: the same text is printed as a statement.

**The steps** (code, in this order; progress lines start with `Proof:`):
1. Your tests on before, then on after, each in its copy with the filtered environment (no KEY,
   SECRET, TOKEN or PASSWORD variables) and the time limit (the whole process tree is ended). Per-test
   results come from JUnit XML: `**/target/surefire-reports/TEST-*.xml`,
   `**/target/failsafe-reports/TEST-*.xml`, `**/build/test-results/**/TEST-*.xml` (DTDs and outside
   entities refused). Without reports only the exit code counts, and the line says so. If the tests
   on before cannot run or do not finish, the proof stops (nothing counted).
2. Your app is stopped; before starts from its copy (same command, ready checks and environment);
   the check that a Java app runs its own code (below); the answer check; the step-up at this chat's latest levels and seconds of the page (else 10, 25,
   50, 100 users, 20 s each); stopped.
3. The same for after.
4. Always: your own app is restarted from your folder (in a chat), then the copies are removed.
   App starts, builds and your tests are not counted toward the testing minutes; their times are
   printed at the end.

**Apps started with Docker.** Ending `docker run` or `docker compose up` leaves the container running. When
DevBuddy stops such an app, it also stops the one container that publishes the app's port (`docker stop`; it is
not removed). Other containers, also those of the same Compose project, are left alone.

**The app's own code (Java).** After each copy's start the program that answers is asked for its class
path (nothing is loaded into it, its start command stays as it is). Every class whose source file is in
your project must come from that copy and be the same as one compiled there. So a jar in another folder,
and a part of your project taken from the local Maven store, give NOT RUN with what to do, never a
verdict. The same when DevBuddy can't tell: the app runs in Docker, in a separate server such as Tomcat,
or without any class of your project on its class path.

**The answer check.** Before each copy's load test the page's request is sent 3 times (the same body
file). Each answer's status class (2xx, 4xx, ...) and the set of its JSON field names (nested names as
paths, arrays as `[]`) are kept; values never are. "Same" means the same status classes and field
names as before. Your `--app-start` command must give every start the same starting data (the demo
seeds fixed data into a fresh database on every start); DevBuddy cannot reset an app's data, and the
answer check is what shows when the two copies do not answer alike.

**Each copy's own settings.** A proof leaves the setting placeholder out of `--app-start` together
with its option word (`-PoolSize {pool_size}` goes; so does `--pool={pool_size}`), so each copy runs
with the settings committed in it. A bare positional placeholder cannot be left out and the proof is
refused with the reason. Experiments and normal starts are unchanged.

**The verdict** (code, never the model), at the highest level both runs reached, slowest 5% (p95):

| Result | When |
|---|---|
| BROKE SOMETHING | a test that passed before fails or is missing after (without reports: the command passed before and fails after), the answers changed, after had errors at a level where before had none (the count is printed), or after did not start |
| PROVEN | none of that, p95 improved by at least 20% (`Thresholds.FIX_MIN_IMPROVEMENT`; same-code runs varied 10-15%), the target is met, and the tests ran |
| IMPROVED | improved by at least 20% but above the target, or the target met without tests ("Tests not run, so not proven.") |
| NO REAL CHANGE | changed by less than 20% either way |
| WORSE | p95 worse by at least 20% |

When after's answers changed, it had errors where before had none, or it did not start, the speed line
is `Speed not compared: after's answers changed (status 2xx -> 4xx).` (or the other reason) and the
result has no before/after p95: an after that fails can be fast for the wrong reason. A failing test
alone still shows the speed.

The Proof section is written by our code (the model cannot write it) and names the branch, never "the
proposed fix":

```
Proof (DevBuddy) - branch fix/faster-orders: PROVEN
  Slowest 5% at 100 users: 957 -> 212 ms (-78%), within your 500 ms target.
  Your tests: 42 passed before, 42 passed after.
  POST /orders answers: same status and fields
  Runs: before <runId>, after <runId>
```

In a chat, a proof's runs join this chat's runs, its numbers back replies and reports, its before and
after are an allowed comparison of two test sessions, and it opens a new report round: the report's
Proof section shows it instead of "Not yet tested". The instruction: call `prove_fix` to test or prove
a fix, branch or commit; never say a fix works unless a result says PROVEN; relay DevBuddy's result
line; no branch yet: commit the fix on a branch first.

`chat --prove` saves the proof as a chat (`chat --list`) and starts only the two copies. Exit codes: 0
PROVEN, 7 any other result (also a refusal or a stop), 6 when the current code's copy does not start,
and the usual codes for usage, map and store errors.

## The DevBuddy page (`chat --ui`) (2B-4, 2B-4b)

The same chat, in your browser, on your own machine: add `--ui` to any chat command (with every chat
option; not with `--prove`, `--list` or `--check`). The page only **shows** what DevBuddy's code
computes: no new verdict, no new AI, no number changed. Without `--ui` the console chat is unchanged.

**The terminal** prints one line, `DevBuddy page: http://127.0.0.1:<port>/#<token> (opened in your
browser)`, opens your default browser (through the JDK, no shell command; if it cannot, open the link
yourself), then only short status lines (`Working on your question...`, `Waiting for your answer in the
page.`). Closing the browser does not end the chat: End chat in the page, or Ctrl+C in the terminal,
does (the same clean stop as always: the app stopped, a proof's copies removed). A reload or a second
tab gets the whole chat again.

**Security.**
- The JDK's own HTTP server, bound to 127.0.0.1 only, on a free port (or `--ui-port <n>`, 1024-65535).
- Every request: the Host header must be `127.0.0.1:<port>` or `localhost:<port>` (no DNS rebinding);
  an Origin, when sent, must be the same. Otherwise 403. No CORS headers.
- A random 256-bit token per chat. The link carries it in the `#fragment`, which a browser never sends
  to a server; the page keeps it for that tab (`sessionStorage`, never a cookie) and sends it in the
  `X-DevBuddy-Token` header with every data and command request. A missing or wrong token: 403. The
  page's own files (a fixed list in the jar: code only, no data) need only the Host and Origin check,
  because a browser cannot add a header when it opens a link.
- Only those files are served (no listing); `Content-Security-Policy: default-src 'none'; script-src
  'self'; style-src 'self'; connect-src 'self'; img-src 'self'; base-uri 'none'; form-action 'none';
  frame-ancestors 'none'`, `nosniff`, `no-referrer`, `no-store`. The page makes no outside request, ever.
- The token is printed once, in that line; it is never saved in the chat file, a log or an event.

**Events** (`GET /events`, Server-Sent Events read with `fetch` so the token can go in a header; kept in
memory for the chat, so `?after=<seq>` replays what a page missed): `config`, `user`, `agent` (as shown
after the reply guard, with `notChecked`), `approval` (id, kind test / experiment / proof, the exact
question), `answered`, `line` (the tools' progress lines; during a run with its `group`, and a running
level's line with a `key` and `live`), `steps` (a run's summary line), `busy` (working or idle, and the
status line), `progress` (a level warming up or running),
`level` (a finished level's numbers), `flow`, `verdict`, `target`, `budget`, `report` (the same sections
and lines the console prints, built from one structure), `experiment`, `proof`, `proofStart`, `notice`,
`error` (a plain line, never a stack trace), `ended`.

**Commands** (POST, JSON, token required): `/ask {text}`; `/approve {id, yes}` (the first answer
counts, a second is ignored; in page mode approvals come only from the page, the console is never
asked); `/prove {ref}` ("Test a fix": `prove_fix` called in code, through the same approval, saved and
logged like a model's call, on the page of the chat's latest step-up); `/exit`. `GET /branches` lists
your local branches, newest commit first, without the current one (the proof's before), at most 10,
with one more preset git command (`for-each-ref --sort=-committerdate --format=%(HEAD)
%(refname:short) refs/heads`) and the proof's safety (hooks off, filtered environment, only names the
ref check takes).

**One thing at a time.** From an accepted question or "Test a fix" until DevBuddy is done with it (the
answer is in, the test, experiment or proof has finished, no approval is waiting), it is busy: `/ask`
and `/prove` answer 409 with a plain reason ("DevBuddy is still working on your last request; wait
until it is done"), so a second click starts nothing even if the page were wrong. `/approve` and
`/exit` always work. The page disables the input, Send, the branch list, the branch field and Prove,
and shows a status line next to them, from the chat's own events: "Thinking...", "Testing 50
users..." ("Experiment: testing 50 users...", "Proof: testing 50 users..."), "Proving fix/x...",
"Waiting for your answer above". End chat is never disabled.

**What the page shows.** A header bar (base URL, map, target, model, tests left, a live / reconnecting
dot, End chat). Left: the chat, approval cards (Yes / No, or the Y / N keys; then "You said yes,
15:02"), progress lines, the input (Enter sends) and "Test a fix" (a branch list and a free field).
A run's progress (a test, an experiment, a proof) is grouped: the running level is one line updated in
place ("Testing 50 users... 12 of 20 s"), then replaced by the console's own finished line; finished
lines collapse under one summary line written by the code ("Load test of POST /a: 2 levels done (25,
50 users)", "Proof of fix/x on POST /a: 7 steps, 4 levels done (...)") that opens to show them.
Right: the verdict strip (the code's verdict line), the flow graph, the response-time chart (slowest 5%
and average per level, the target as a dashed line, met / missed in green / red, the running level as
an open point), the Experiment and Proof cards (before / after bars against the target; no bars when a
proof's speed was not compared: its reason instead) and the report's sections (evidence references in
a muted monospace line under each claim).

**The flow graph** (`ui.FlowBuilder`, code; `flow.js` only draws it):
- After each level, from that run's hotspots and the map's paths of the page: the page, the methods
  the traces saw, the connection pool, each observed database; "outside calls" and "not on the map"
  when the run has unmatched time of those kinds. At most 12 steps; the methods with the least time are
  grouped as "other steps".
- Edges: the map's caller to callee, skipping callers the traces did not see; "x50" (drawn with the
  times sign) when a step is called more than once per request. Methods that use an observed database
  reach it through the pool. The edge with the most calls per request (above one; `heaviest`, marked
  by the code) is thicker, in the bad colour, its label 13 px bold.
- Layout: columns of fixed-width boxes with a fixed gap, centred (no empty middle). When narrow the
  gaps shrink, then the boxes, then the graph scrolls sideways: boxes never overlap. A step keeps its
  place while it stays in its column; one that moves (the database once the pool is measured) takes the
  lowest free row of its new column.
- Colour by share of the request time: below 10% neutral, 10-40% amber, above 40% red
  (`Thresholds.FLOW_WARN_SHARE`, `FLOW_BAD_SHARE`); the share is always written in the step.
- Dots: rate = the level's requests per second x calls per request; slower along longer calls (0.6 to
  3 s); at most 400 on screen ("1 dot = N calls"). The pool's queue fills by its wait share.
- Before a page's first measured level: its path from the map alone, grey, no dots, no numbers,
  "waiting for the first level".
- During a proof: the before and after flows, named by their commits, side by side when each half
  has room for its columns, otherwise one above the other.
- While a level is being measured the dots stand still, the animation stops and "measuring..." shows
  on the graph; they move again between levels. Measured on a 12-core laptop (headless Edge, a flow at
  the 400-dot cap): the moving dots took 24-43% of one core in the browser, 1-2% without them or while
  paused; next to a CPU-bound loopback load level they cost about 3% of its requests per second and 8%
  on its slowest 5% (10-18% fewer requests in slower runs). So the page never slows the level it shows.
- `prefers-reduced-motion`: no moving dots; thicker lines carry more calls.
- Small print: "Drawn from measured traces (about 10% of requests sampled). Dots show rates, not
  individual users." (the run's real sample ratio).

**Design.** Plain HTML, CSS and JavaScript from the jar (no framework, no build step, no web fonts);
the chart, bars and flow are drawn by our own SVG and canvas code. The design system lives in
`app.css` only: the given colours, the system and monospace font stacks, a 4 px grid, 1 px borders,
a shadow only on approval cards. `--muted` and `--warn` fail WCAG AA as text, so they are used only for
dots, borders and fills. Every text is at least 13 px, the header bar included (`PageFilesTest` checks
each font size). Below 1100 px wide the panes stack.

**The running level, live.** About once a second while a level runs, the runner's load generator hands
over its numbers so far (requests, errors, rate-limited answers, the average, and the slowest 5% from a
histogram with 5%-wide buckets, so "about"). The chart shows them as the running level's open point and a
line under the chart. They come from shared counters filled alongside each request's own recording; the
level's final numbers are exact and computed as before (`LoadProgressTest` in the runner).

**Known limits of the page.**
- The flow updates once per finished level (about every 20 s): a trace's spans arrive in several
  batches, so a one-second window would hold half-finished traces and show numbers DevBuddy never
  measured.
- Outside HTTP calls are one unnamed group: the runner never reads which service a client span calls.
  Neither unmatched group has an edge (their callers and rates are not measured).
- A proof's after copy is drawn with your current map's names: methods only the fix adds show as
  "not on the map".
- The page shows a resumed chat's earlier reports as they were printed then.

## "What could break my app?" (Flask and Django)

An AI agent reads what DevBuddy measured on every page and asks questions about the suspicious ones. It asks; it tests
nothing, and it never says that something broke, held or is safe.

1. **Approval.** Which pages are opened, how often, what is sent to Google, and "Is this a test database, not real customers'
   data?". A no stops it: nothing is opened, nothing is sent.
2. **Facts, by code, no AI.** Which page is slow is not known before opening them. So each page is opened once to warm up and
   once more for a look; neither is counted. That look only decides the order: the slowest pages are measured first, so the
   time limit cuts off the fast ones. Then 1 user and 10 users open it for 5 s each. Every time says how many requests it
   comes from; fewer than 5 is called "too few to rely on". "Not measured" is never written as 0. "Where the time goes with
   1 user" gives the measured shares for every page: calculating, database, waiting for a connection, other. It is a
   measurement, not a cause. Every moment is counted once, so together they are 100%.
3. **The AI** picks at most 5 pages (1 call), asks at most 3 questions about each (1 call per page) and marks the best 5
   (1 call). At most 10 calls, 15 minutes in all. Google's own library would repeat a failed call without telling; that is
   switched off here, so 10 means 10.
4. **Code checks every question.** Its fact must exist, belong to the page and be measured. Every number must be a fact of
   the page or listed as one to try, and a time or a share must be said about what it was measured for. Rejected questions are kept, with the reason.
5. **The page** shows the best 5 as cards, the rest under "More questions". A card has the question, who gets hurt, "We measured:
   ..." (written by code from the fact) and the test or "no test yet". A number to try has its own line: "We will try: 50 users"
   when the card's test can do it, else "To try, no test yet: 100 lines". A measured number is never listed there.

- **Only an app that DevBuddy started**, because only then it can look inside. Pages behind a login are opened with the test
  account that is already logged in; without one they are listed as "not looked at, needs login". Pages whose names say that
  they change something are never opened (the same list as Quick Check).
- **Not reliable.** If the app refused more than half of a page's requests ("too many requests"), with 1 user or with 10, the
  page is listed as "not reliable" and the AI gets nothing about it.
- **What is sent** (`FactSheet.json`): page names, function names, names of values in the address, and numbers. Never code,
  SQL, values, cookies, passwords, host names, files or lines. A name that isn't a plain name is sent as "page 3". Before each
  call the text is searched for secrets once more; if one is found, nothing is sent.
- **"Too many requests" from Google**: DevBuddy waits 60 s and says so. It is not counted as a bad answer.
- **Never an empty result.** No key, no internet, no page, or no question that passes the checks: it says why and shows 3
  fixed questions (a crowd, half the connections, a slow database), marked as fixed. Only your own no or Stop shows nothing.
- **No look inside the app** (for example when the tracing packages are missing): the approval says so first, and that the
  questions will be weak.
- Each run is saved in DevBuddy's data folder under `questions`, with the model's name, the instruction and every text sent.
- **Calculating time** is the processor time of the request's own thread, without the time inside database calls (SQLite works
  inside the app's process) and without DevBuddy's own tracing. On Windows it is read from the processor's cycle counter: the
  usual clock looks only every 16 ms and saw 1.1 of 7.3 ms on a page with many database calls. It is
  not measured for async apps, nor when DevBuddy can't time the database driver.
- **What tracing costs.** Measured on 27 Dec 2026 with 1 user: a page with 52 database calls needs 18 ms of processor time
  without tracing and 39 ms with it, a page with 6 calls 18 and 20 ms. Most of that is taken out of the facts; 0.1 to 0.2 ms per
  database call stays in "calculating".
- **With 10 users**, a database call also includes the wait until Python lets the request go on; the fact says so. How many of
  the app's processes answered is a fact too: one process calculates one request at a time.
- **Known weakness: a long calculation.** On a page that mostly calculates, the AI (gemini-3.5-flash-lite) should ask about that
  calculation with several users. It named the calculation in 1 of 10 runs, although the measured share is in its facts. Mostly
  it only asks what happens with more users. This is accepted, and DevBuddy writes no question of its own instead.

`POST /repo/questions` starts it; `benchmark/questions.py` judges it.

## The response-time target (our code decides "can handle")

Every step-up level is judged against the target **by our code**, never by the model:
- a level `meetsTarget` when it answered requests, its p95 is under the target, and its error share
  is below the runner's 1% breaking threshold (errors count, but never decide on their own); a level
  whose every request was rate-limited is not measurable (`null`);
- `meetsTargetUpToUsers` counts up from the lowest level and stops at the first miss (null when the
  first level misses);
- the verdict line, e.g. `Meets the target (slowest 5% under 1000 ms) up to 50 users; not at 100
  (1137 ms).`, also `... at every level tested, up to 100 users.`, `Does not meet the target (...)
  at any level tested; at 10 users: 1290 ms.`, and `No verdict against the target (...): no
  step-up test of POST /checkout ran in this chat.`

When the person states a target in the chat ("my target is 500 ms"), the model calls `set_target`;
the new value is used from then on and saved (`target` in the chat file, plus a `target` entry).
The model is told the target once at the start of each session.

## Data notice

At the start of every chat DevBuddy prints:

> Sent to Gemini: page and step names and test numbers. Never your source code, secrets or database contents.

- **What Gemini sees:** your messages, the agent instruction, and the tool results. Those are page
  names ("POST /checkout"), step names ("CheckoutService.checkout"), database and setting names,
  node ids, and the numbers from saved and new test runs.
- **What it never sees:** source code, file names or lines (the map's evidence is never passed
  on), SQL, database contents, secret values, absolute paths, the API key.
  `ToolResultsAreSafeTest` and `ChatFlowTest` check what the tools return and what the model is sent.
- **The only network call** is the Gemini API. ADK reports through the OpenTelemetry API only, and
  nothing is exported (`NoTelemetryTest`). Load is sent only to the app on this machine.

## The API key

- It is read **only** from `GOOGLE_API_KEY` (the variable Google ADK's Gemini docs use). It is
  passed straight to the Gemini client (Gemini API mode, not Vertex), so a `GEMINI_API_KEY` is
  ignored.
- It is never printed, logged or saved. Saved chats hold only the variable's name.
- When it is missing or empty, `chat` prints one line and exits 2:
  `chat: set GOOGLE_API_KEY to your Gemini API key (it is read only from that variable, never shown and never saved).`
- To set it for the current PowerShell session only, without it showing on screen or in history:

  ```
  $k = Read-Host "Gemini API key" -AsSecureString
  $env:GOOGLE_API_KEY = [System.Net.NetworkCredential]::new("", $k).Password
  Remove-Variable k
  ```

  Close the window, or run `Remove-Item Env:GOOGLE_API_KEY`, to forget it.

## Tools

The tool list is fixed. Names and descriptions use neutral words (pages, steps, databases, pools,
settings), never Java-only words, so a Python adapter can plug in later (`NeutralWordsTest`).
Each tool returns small JSON and wraps the runner's tested code.

| Tool | Approval | Wraps | Returns |
|---|---|---|---|
| `list_pages` | no | `GraphQueries.pages` | each page, its id and the step that handles it |
| `describe_page(page)` | no | `GraphQueries.ask trace` + `pools` | the steps, databases, connection pools, outside services and settings, with certainty |
| `list_runs(page?)` | no | `RunQueries.runs` | saved runs: page, users, avgMs, p95Ms, rateLimited, traced requests, session, date, fromThisChat |
| `run_hotspots(runId)` | no | `RunQueries.hotspots` | per step, database and pool: calls, own and total ms per request, selfShare; the pool wait; the page's own time; the unexplained share; findings |
| `run_stepup(page, levels, secondsPerLevel)` | **every time** | `angio.StepUpRun` | per level: users, avgMs, p95Ms, errors, rateLimited, runId, meetsTarget; target, meetsTargetUpToUsers, verdict; findings; breaking point; budget left |
| `run_experiment(page, setting, value)` | **every time** | `experiment.ExperimentTool` (the app restarts, the same step-up, the restore) | baseline and experiment run ids, per-level comparison, classification, summary, finding, restored, budget left |
| `prove_fix(page, ref)` | **every time** (`--prove`: the command) | `proof.ProveTool` (two worktrees, your tests, both copies started, the answer check, the same step-up twice, the restore) | result, Proof lines, before and after run ids and levels, tests and answers per copy, the change's counts and flags, budget left |
| `set_target(p95Ms)` | no | `verdict.Target` | the new target and the verdict of every step-up in this chat against it |
| `submit_report(...)` | no | our checker and renderer | accepted / sent back with the problems |

## Findings: known problem patterns (our code, not the AI)

`findings.Findings` reads one run's measurements and flags known patterns. `run_hotspots` returns
them for its run; `run_stepup` attaches those of the highest level with traced data
(`findingsFromRunId`). Each finding has `kind`, `role`, `text`, `evidence` (runId + metric + node,
citable in the report) and `numbers` (the values its text uses, also derived ones such as ms per call).

| Kind | Role | When (named constant) | Text |
|---|---|---|---|
| `MANY_DB_CALLS` | possible cause | database calls per request > `MANY_CALLS` (10) | `About 53 database calls per checkout - possible N+1 pattern (one database call per record). Most come from CartItemRepository.findById (50 per checkout).` |
| `POOL_WAIT` | **symptom** | wait for a connection > `POOL_WAIT_SHARE` (0.30) of the time | `Requests wait for a free database connection (89.7% of time). This shows the line is full, not why - check how long each request holds a connection.` |
| `SLOW_DB_STEP` | possible cause | a step that uses a database (or the database) with <= `SLOW_MAX_CALLS` (3) calls per request and > `SLOW_CALL_MS` (100) ms per call | `Report.build takes about 240 ms per call (1 call per checkout) - possible slow database step.` |
| `UNEXPLAINED_TIME` | limit | unmatched share > `UNEXPLAINED_SHARE` (0.20) | `DevBuddy can't see where 23.4% of the time goes.` |

Possible causes come first, then symptoms, then limits; a run without traced requests has none.
The word "per checkout" comes from the page's own path (`POST /bookings` -> "per booking"); no page,
step or number of the demo is written in the agent's code (`NoHardcodingTest` scans `src/main`;
`BookingsFixtureTest` runs findings, verdict and the evidence guard on an unrelated app).

**Every threshold, tolerance, limit and default** (findings, target, evidence tolerances, model
retries and time limit, budget, sizes) is a named constant in `com.proofix.agent.Thresholds`.
A wait for a connection is a symptom: it shows the line is full, never why.

## Before every load test: caps, budget, approval (all in code)

`run_stepup` does these steps in order. The model only asks for a test; it never decides one runs.

1. **Caps.** The runner's own `StepUpRun.prepare` checks: at most 10 levels, each 1-200 users,
   going up; the loopback rule; the page is on the map and has no path variables. The agent also
   requires 5-120 seconds per level.
2. **Budget per chat:** at most **5 tests** and **10 minutes of testing**, measured with an
   injected clock.
   - A test whose estimate (10 s warm-up + levels × (seconds + 3 s)) does not fit is refused
     before you are asked.
   - The time is checked again before every level. A test that runs over is cut between levels,
     and the result says which levels were not run.
   - When the budget is used up, the model is told to report what it knows and list what it
     still doesn't know.
3. **Approval.** The `Approver` asks, e.g.
   `Run a step-up test on POST /checkout: 10, 25, 50, 100 users, 30 s each (about 2 min 22 s)? [y/n]`.
   - Only `y`/`yes` runs the test. `n`, end of input, or three unclear answers mean no.
   - A no costs nothing; the model is told to continue without that test.
4. **The test.** It prints progress lines in the chat, e.g.
   `Testing 25 users... done: avg 305 ms, 0 errors` (or `..., 812 rate-limited`). Every answer that is
   not 2xx is an error (the runner's rule; 429, and 503 with Retry-After, are rate-limited), and errors
   are split by class: `done: avg 12 ms, 250 errors (4xx 250)`; each level's result has
   `errorsByClass`. Each level is
   mapped onto the graph, as `angio stepup` does.

**Rate limits.** 429 answers, and 503 answers with `Retry-After`, are `rateLimited`: not errors,
and never a breaking point (see the runner README).
- When a test sees them, its result has `rateLimiterSeen`. The agent must say the limiter kicked
  in (protection working, not the app breaking).
- If a report cites such a run without "tested with the rate limiter on" under its limits, the
  checker adds it.
- DevBuddy never tries to get around a limiter.

At most 30 model calls per question (ADK `RunConfig`).

## The report

The model hands in the report as structured data (`submit_report`). Our code checks it and prints
it; the model does not write the report text.

- **Problem found:** Problem, Root cause (measured or hypothesis), Evidence, Experiment (when one
  ran), Proposed fix (always "proposed, untested"), Proof (DevBuddy's Proof section when a
  `prove_fix` ran for the page in this chat, else "Not yet tested - no before/after run of a fix.";
  an experiment tests a guess, not a fix, and the model's own proof text is always ignored), plus
  Limits and Still unknown. The healthy shape shows a Proof section too when a proof ran.
- **No problem found:** Verdict (e.g. "No problem found up to 100 users"; never "perfect"), Why it
  holds up (each reason with a measured number), Evidence, Limits of this test, Watch-outs (the
  part closest to its limit), plus Still unknown.

**Evidence references.** Every claim carries at least one:
- `{runId, metric}`, a run metric: avgMs, p95Ms, errors, rateLimited, requests, tracedRequests,
  unmatchedShare, poolSize, users;
- `{runId, metric, node}`, the metric of one step, database, pool or the page itself in that run:
  callsPerRequest, totalMsPerRequest, selfMsPerRequest, selfShare;
- `{node}`, a node on the map.

Each reference may carry the `value` the claim relies on.

**What our code writes (never the model):**
- the heading: `Target not met - <page>` when the page's latest step-up in this chat missed the
  response-time target, whatever shape the model chose (a healthy report then is sent back once);
- `Measured against the target (DevBuddy)` with the verdict line, at the top of both shapes;
- the fix's status, the proof, and the removal lines below;
- `Experiment (DevBuddy)`: for each experiment on the page, the setting and value (was ...), the
  classification, the summary and the two run ids. It is not in the tool's schema.

**Settings in the fix.** A proposed fix that suggests changing a setting whose experiment on the page
showed QUEUE_MOVED or NO_EFFECT is sent back once; on the last try only its sentences (and `;`
parts) about that setting are removed, with a visible line such as `(DevBuddy removed the part about
the database connection pool size: the experiment showed it is not the cause.)`. A sentence that
mixes the real fix and the setting goes as a whole. After CAPACITY, or without an experiment, the fix
may name the setting; it stays "proposed (untested)".

**For people:** numbers in claim and reply text are shown rounded (whole milliseconds, one decimal
under 1 ms; one decimal for percentages; whole call counts from 10 on) after the guard checked them
as written; evidence references keep the exact stored values. Everything printed is plain ASCII
(" - " for a dash, "..." for an ellipsis, "x" for times), the model's text included, because a
Windows PowerShell 5.1 console shows other characters as "?" (`AsciiTest`).

**The evidence guard (`ReportValidator`).** Each claim fails when:
- a reference does not exist (run, metric on that run or node, map node);
- a reference's `value` does not match the stored measurement (ms within max(1%, 1 ms); a share
  within 1%, or written as a percent within 0.5 points; a count within max(1%, 0.5));
- a number in its text is not backed by this chat's tool results, the cited runs or their findings
  (`NumberCheck`, same tolerances; numbers the person typed do not count in a report);
- (healthy) a reason has no measured number.

A report with failing claims or shape problems is sent back once with the list. On the second try
every claim that still fails is **removed** and shown as `Removed: a claim not backed by
measurements.`; a required section left empty shows `Not established by the measurements.`. Only
shape problems that cannot be removed cleanly leave the `UNVERIFIED: ...` banner.

What is fixed for the model rather than refused (no try used, listed under the result's notes,
printed only with `--debug`): a `rootCause` without a `status` is a hypothesis (the declaration also
requires it; an unknown status is still a shape problem), and a node given with a whole-run metric
(p95Ms, avgMs, errors, ...) is dropped. Everything that changes meaning is refused as before.

**Report rounds.** A round opens at chat start and whenever `run_stepup` or `run_experiment` returns
`ran: true` (any turn, also the same turn). It has the two tries above and ends when a report is
shown or `submit_report` crashed. After that every `submit_report` gets `The report is already final.
Do not call submit_report again; answer the person briefly.` without a check, until a fresh test
opens a new round. A new question does not reset the tries.

**One nudge.** At the end of a turn that ran a fresh test without calling `submit_report`, DevBuddy
sends the model one message, `You ran tests in this turn but did not call submit_report. Call it
now.` (not shown, saved as a `nudge` check, no retry: the report keeps its two tries).

**DevBuddy's own results.** If a turn ran fresh tests and still no checked report was shown, our code
prints `No checked AI report this time. DevBuddy's own results:`, the verdict block, the Experiment
section (if one ran) and `Root cause and fix: not shown (not checked).`; the model's reply follows
under `Not checked as a report:` (still through ReplyGuard). A text that only looks like a report is
never presented as a checked one. The block is saved as a `fallback` entry and reprinted on `--resume`.

**When DevBuddy itself fails.** An unexpected exception in any tool is a bug in DevBuddy: you see one
plain line, e.g. `DevBuddy hit a bug while checking the report. Details saved to
logs\<chat id>-errors.log` (relative to the DevBuddy data folder). The stack trace goes only to that
file (redacted messages, no tool arguments, no environment values), and to stderr with `--debug`.
The model gets `{"error":"internal","note":"Do not call this tool again in this turn. Do not write a
report yourself; DevBuddy shows its own results."}`, never a class name. The saved chat records a
`crash` check without the stack trace.

**On the console** the model's Markdown emphasis and code marks (`**`, `__`, backticks) are removed
from replies and claim texts; the saved chat keeps the text as written.

`rootCause.status = "measured"` stays only when the root cause cites the evidence (run + metric +
node) of a finding with role "possible cause"; otherwise our code makes it "hypothesis" and the
report says `(DevBuddy changed this from measured to hypothesis: no 'possible cause' finding
supports it.)`. A wait for a connection alone is a symptom, never the measured cause.

Every check is saved as a `check` entry (try, what failed, what our code did); the saved `report`
entry keeps the rendered text, so `--resume` shows exactly what was shown.

**Names:** the printed report shows readable names (`CheckoutService.checkout`, `Postgres`, `the
database connection pool`), never raw node keys. The keys stay in the JSON references.

## Follow-up answers: the same evidence guard (`evidence.ReplyGuard`)

The agent's free-text replies are held back until its turn ends, then checked:
- **Numbers.** Every number must be backed by this chat's tool results (and the runs a shown report
  cited), with the report's tolerances (`NumberCheck`). Ignored: numbers in names, ids, versions,
  paths, clock times, list numbering, "slowest 5%", and the target. Numbers the person typed count
  only as bare counts (users, shoppers, requests, levels), never with %, ms or s: "is it 95%
  waiting?" does not make "yes, 95%" true.
- An unbacked number gets **one** correction request to the model (at most 5 model calls). If the
  corrected reply is still unbacked it is shown with one line:
  `Warning: these numbers are not backed by your measurements: ...`. The first reply is not shown.
- **Untested suggestions** (a simple keyword check): a clause with a change verb (increase, raise,
  lower, reduce, add, change, set, switch, batch, cache, ...) and a thing to change (pool, setting,
  config, code, query, call, connection, index, timeout, size, limit, ...) gets
  `Note: this suggestion is untested in your app.`, unless the reply says `proposed (untested)` or
  `General advice, not measured in your app:`, or the clause negates it (don't, do not, not, never,
  avoid, instead of, won't, rather than, ...). Limits: other wordings are missed ("a bigger pool
  would cut the wait"), a negation elsewhere in the clause hides a suggestion, and a statement of fact
  with such words gets the note.
- Every check is saved as a `check` entry (`kind: reply`, the reply, the numbers checked, those that
  failed, what our code did, whether the note was added).

## Saved chats

- **Location:** `<DevBuddy data folder>\chats\<id>.json`, i.e. `%LOCALAPPDATA%\DevBuddy\chats\`
  on Windows (`~/Library/Caches/DevBuddy/chats` on macOS, `$XDG_CACHE_HOME`/`~/.cache` +
  `DevBuddy/chats` elsewhere). `-Ddevbuddy.data.dir` moves the data folder.
  - DevBuddy refuses a chats folder inside a git working tree.
- **Id:** `yyyyMMdd-HHmmss-<4 hex>`. The file is replaced atomically after every entry.
- **Format** (`schemaVersion` 1): `id`, `startedAt`, `model`, `graphName` (file name only),
  `budget {testsUsed, secondsUsed}`, and `entries`, each with `type` and `at`:

  | Entry type | Fields |
  |---|---|
  | `user` | `text` |
  | `agent` | `text` |
  | `tool_call` | `tool`, `args` |
  | `tool_result` | `tool`, `result` |
  | `approval` | `question`, `answer` y/n |
  | `report` | `verified`, `report` (the JSON) |
  | `notice` | `text` |
  | `app` | `text`: always `app start command: set` |

- **Never stored:** the API key, absolute paths (also removed from what you type), the base URL,
  host names, SQL, the `--app-start` command.
- **`chat --list`** shows each chat's id, start time, number of tests and first question.
- **`chat --resume <id>`** (with `--graph` and `--base-url` again):
  - reprints the chat and its reports;
  - keeps the chat's budget;
  - gives the model the earlier conversation once, as context.

## When Gemini fails

DevBuddy searches the whole cause chain of the failure (the real call arrives wrapped). It prints
**one plain line** with Google's HTTP status and message, passed through `Redact` so the key and
paths never appear. In a chat, the line ends with "; your chat is saved, resume with chat --resume
<id>". The chat then stops (no new `you>` prompt), and the same line is saved in the chat file as a
`notice`. `chat --check` prints the same line without that ending.

| Gemini answered | Line | Retried | Exit |
|---|---|---|---|
| 400 with `API_KEY_INVALID` / "API key not valid", 401, 403 | `Gemini rejected the key in GOOGLE_API_KEY (HTTP 400 INVALID_ARGUMENT: <Google's message>)` | no | 2 |
| 404 | `Gemini has no model <name> for this key (HTTP 404 NOT_FOUND); try --model gemini-flash-latest or --model gemini-flash-lite-latest` | no | 2 |
| other 400 | `Gemini refused the request (HTTP 400 <status>): <Google's message> (ClientException)` | no | 1 |
| 429 | `Gemini is rate-limiting your key` | 3 times (2, 4, 8 s) | 5 |
| 5xx | `Gemini is not answering right now (server errors) (HTTP 503 UNAVAILABLE)` | 3 times (2, 4, 8 s) | 5 |
| no answer within 90 s (`RetryingLlm.CALL_TIMEOUT`) | `Gemini did not answer in time` | 3 times (2, 4, 8 s) | 5 |
| anything else | `DevBuddy stopped unexpectedly: <root exception type>: <message>` | no | 1 |

Every retry prints one line first: `Gemini is busy, retrying in 2 s (attempt 1 of 3)...` (429/5xx) or
`Gemini did not answer in 90 s, retrying in 2 s (attempt 1 of 3)...` (time limit).

The model's 30-call limit per question is not a failure: DevBuddy says so and the chat goes on.

**Real-run note (2B-2a, fixed).** The first real run failed every question, because `list_pages`
declared an OBJECT with empty `properties`, which Gemini refuses with HTTP 400. Tools without
parameters now send none. `DeclarationRulesTest` checks every declaration against Gemini's rules,
and `chat --check` runs the same check before its call.

## Exit codes

| Code | Meaning |
|---|---|
| 0 | done (`chat --check`: OK) |
| 1 | unexpected failure, or Gemini refused the request (HTTP 400) |
| 2 | usage error, `GOOGLE_API_KEY` missing, the key rejected (400 API_KEY_INVALID, 401, 403), or the model not found (404) |
| 3 | code map missing or unreadable |
| 4 | the chat could not be saved or opened |
| 5 | model unavailable: 429 or 5xx after the retries (chat saved) |
| 6 | with `--app-start`: the port was already in use, or the app did not start (`--prove`: the current code's copy did not start) |
| 7 | `--prove`: the result is not PROVEN, or the proof was refused or stopped |

## Module rules

- `agent/` is a standalone Maven module next to `runner/`.
- It depends on `devbuddy-runner:lib` and `com.google.adk:google-adk` **1.15.0** (latest stable,
  2026-11-26).
- `jackson-bom` 2.23.0 aligns the Jackson 2.x family to the version Relate is built against
  (`DependencyVersionsTest`).
- The runner never depends on the agent, and the agent never uses Relate directly
  (`ModuleBoundaryTest`).
- `devbuddy-agent.jar` is about 250 MB because ADK brings its MCP, gRPC and Google Cloud
  dependencies; trimming them is a later task.

## Tests

`agent\mvnw.cmd -f agent\pom.xml test` (after `runner\mvnw.cmd -f runner\pom.xml install`).

- **No real AI, no internet.** `ScriptedLlm` is a scripted model behind ADK's own model extension
  point (`BaseLlm`). It drives whole chats through ADK's real runner and tool loop.
- Surefire blanks `GOOGLE_API_KEY` and `GEMINI_API_KEY`, so no test can reach a model.
- The model's time limit uses a `TestScheduler` (`ModelCallTest`), so nothing waits for 90 s.
- `NightReplayTest` replays the first real run (26 Nov): the scripted model names the full pool the
  measured root cause, writes a wrong number and defends "increase the pool"; the test checks the
  code's verdict (target not met at 100 users), the downgrade, the removed claim, the untested fix,
  "Not yet tested", the reply's warning and note, and every saved check.
- `BookingsFixtureTest` runs findings, verdict and the evidence guard on an unrelated app
  (`POST /bookings`, 18 calls per request, 45% connection wait, target 600 ms); `NoHardcodingTest`
  keeps demo words and numbers out of `src/main`.
- `tools\angio\test-ports.ps1` (run by hand) tests start-demo's port check with a stub listener.
- The app is a `FakeApp` (an in-process loopback HTTP stand-in behind `AppProcess.Launcher`) that
  records each start's words and environment; `RealAppLauncherTest` uses tiny Java child processes
  for the environment filter and the process-tree stop. `ExperimentChatTest` runs the whole chat of
  2B-2b-2: fresh step-up, findings, a pool experiment (QUEUE_MOVED on the 25 Nov numbers), the report
  with the code's Experiment section, and the follow-up "should I increase the pool?".
- Load tests use `ScriptedExecutor` with a `FakeClock`, so nothing waits. The one exception is
  `StepUpRateLimitEndToEndTest` (about 30 s). It runs the real step-up against a stub app on
  127.0.0.1 that answers 429 above 50 requests per second.
- Fix proofs use a real git in a temp repository (`proof.TempRepo`): `CopiesTest` (detached copies,
  removed afterwards and after a throw, the folder unchanged, hooks not run, refusals),
  `ChangeChecksTest`, `TestCommandTest` (filtered environment, the time limit with a forked child,
  surefire/failsafe/Gradle reports, a DTD refused), `AnswerCheckTest`, `ProofVerdictTest` (one test per
  result), `ProveToolTest` (the whole proof below the chat, Ctrl+C, refusals), `ProofChatTest` (step-up,
  report, "test my fix on branch fix/faster", yes, PROVEN, the code-written Proof section) and
  `ProveCommandTest` (`--prove`: output and exit codes, no key, no model).
- The page: `UiServerTest` (Host, Origin and token on raw sockets; only the shipped files; the
  headers), `UiChatTest` (the options, the one link line, the token never on disk), `UiEventsChatTest`
  (a scripted chat driven over real HTTP by `ui.PageDriver`: the events in order, approvals only from
  the page, a second answer ignored, a reconnect replaying everything, the report event's lines equal to
  the console's), `UiProofChatTest` (Test a fix through the page's approval, the proof's flows and
  card, the experiment card, `/branches` newest first without the current branch and at most 10, each
  run's grouped progress), `FlowBuilderTest` (nodes, edges, shares, bands, the caps and the dot scale;
  the heaviest edge; the map-only flow), `BusyTest` and `UiBusyChatTest` (409 for `/ask` and `/prove`
  while thinking, during an approval and during a level; idle again after the answer; End chat while an
  approval waits and while a test runs), `UiLinesTest` (groups, lines in place, the summary) and
  `PageFilesTest` (nothing inline, no outside address, text never becomes markup, the colours only in
  `app.css`, no text below 13 px).
- `LastTryTest` replays the 27 Nov report sequence with synthetic ids (refused once, then the last
  try, an experiment present) and leaves out every optional field on the last try.
  `ReportFallbackChatTest` covers the nudge, the fallback block and an injected crash in
  `submit_report` (`CrashChatTest`: the error log and what the model gets).

## Known issues

- `RateLimitTest.aStepUpIntoTheLimiterHasNoBreakingPointAndNoErrors` (runner) can fail when the test machine is busy: it
  failed once in a full test run on 27 Dec 2026 (18 ms went to 150 ms, read as a breaking point) and passed 6 of 6 alone.
- `StepUpRateLimitEndToEndTest` is flaky: it failed twice in full test runs during 2B-2b-2 (a
  breaking point from timing noise under load) and passes when run alone. On 28 Nov (2B-3) it also
  failed three times in a row when run alone, on the code before and after this build, then passed.
- The evidence guard does not check the unit next to a number: a reply once wrote "650.5ns" for a
  value in ms and was accepted. Not fixed yet.
