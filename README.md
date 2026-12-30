DevBuddy

An AI agent that finds out why a web app slows down under traffic, tests its own guesses, and proves the fix, all on the developer's own machine, before release.

Demo video (3 min): <YouTube link> Live replay of a real run: <replay link> Built for Build 2036 (TiE Global Summit) · Track: Applied AI & Agentic Intelligence

The problem

Apps that work fine in testing fail when real traffic arrives: a sale, a ticket launch, a festival rush. When that happens:

a load tester gives you one number ("slowest 5% = 1 second at 100 users") but not why;
an AI coding assistant gives you a fix that sounds right ("increase the database pool");
nobody tests the guess, so teams ship a fix that only hides the problem until the next spike.
What DevBuddy does

A developer asks in plain words, and DevBuddy runs the investigation a performance engineer would:

Step	What happens	Real example (demo shop app)
1. Ask	"Can checkout handle 100 users? My target is 500 ms."	
2. Test	Step-up load test, only after the developer says yes	10 / 25 / 50 / 100 users; target missed from 25 users
3. Find the cause	Traces every step inside each request; rules in code name the cause	53 database calls per checkout, 50 of them one item at a time (N+1); pool waiting 89% of the time
4. Test the guess	Restarts the app with a different setting, re-runs the same test, restores it	Pool 10 → 50: faster, still above target; database time per call rose, so the wait only moved
5. Prove the fix	Runs the developer's tests and the same load before and after on safe git copies	Batch-query branch: 1082 → 142 ms, 4/4 tests pass, same answers: PROVEN · Pool-only branch: 1126 → 601 ms, IMPROVED, not proven

Every verdict (target met or not, the experiment's classification, PROVEN / IMPROVED / BROKE SOMETHING) is computed by DevBuddy's code from measurements. The AI plans and explains; it cannot change a number.

Why you can trust it
Evidence guard: every number the AI writes must match a measured run; failing claims are sent back once, then removed. A cause is "measured" only when a code rule supports it; otherwise it is labelled a hypothesis.
Asks before acting: no load test, experiment or proof runs without the developer's yes.
The AI never gets a terminal: it can only call DevBuddy's preset tools. Commands come from code or from the developer's own options.
Only your own app: load is sent to localhost, or to a staging server you proved you own (a token file on it plus --i-own-this-host), with fixed caps (at most 200 virtual users, 10 levels, 5 tests per chat). DevBuddy never tests a site you don't own. Rate-limited answers (429) are counted, never bypassed.
Code stays local: only page/step names and test numbers go to the AI. Source code, secrets and data never leave the machine; secret-looking environment variables are stripped from the app's environment.
Fixes are proven on copies: git worktrees; the developer's folder and branches are never changed.
Architecture
Developer's laptop (everything runs here)
traces
names + numbers only
DevBuddy agent (Java 21)
Agent loopGoogle ADK
Preset tools only
Evidence guard
Findings & verdictscomputed in code
DevBuddy page(browser, localhost, token)
Load generator(localhost only)
Developer's app+ OpenTelemetry agent
Database
Code map(methods & calls)
Safe copies(git worktrees)
Gemini API(developer's own key)
Tech
Layer	Technology
Agent	Java 21, Google ADK, Gemini (bring your own key; model is swappable)
Measurement	Own loopback load generator, OpenTelemetry Java agent
Code understanding	Code graph of the Spring app (methods, calls, repositories)
Experiments & proofs	App restart control, git worktrees, the app's own test command
Web page	JDK HTTP server, Server-Sent Events, plain HTML/CSS/JS + SVG (no internet needed)
Quality	JUnit 5, 860+ automated tests; the AI is scripted in tests (no network)
Demo target	Spring Boot shop app, PostgreSQL in Docker, HikariCP pool
Repository layout
Folder	What it is
runner/	Code mapping, load generator, tracing and measurement (see runner/README.md)
agent/	The DevBuddy agent: chat, tools, evidence guard, experiments, fix proofs and the web page (see agent/README.md)
demo/quickcart-demo/	The demo shop app with a real N+1 problem
tools/angio/	Scripts to start the demo app with tracing

Local branches fix/batch-cart-items and fix/pool-only hold the two demo fixes used in the proofs.

Run it

Requirements: Java 21, Docker Desktop (for the demo's PostgreSQL), Git, and a Gemini API key in the environment variable GOOGLE_API_KEY (never paste the key into files or commands).

powershell
# build
runner\mvnw.cmd -f runner\pom.xml install
agent\mvnw.cmd -f agent\pom.xml package

# check the key and model
java -jar agent\target\devbuddy-agent.jar chat --check --model gemini-flash-lite-latest

Create the code map of the demo app as described in runner/README.md, then start a chat with the page (from the repository root, with a clean git folder):

powershell
$g = "$env:LOCALAPPDATA\DevBuddy\graphs\quickcart-demo.rl"
java -jar agent\target\devbuddy-agent.jar chat --ui --graph $g --base-url http://127.0.0.1:8080 `
  --body-file <checkout-body.json> --model gemini-flash-lite-latest --target-p95-ms 500 `
  --app-start "powershell -ExecutionPolicy Bypass -File tools\angio\start-demo.ps1 -Graph $g -Db postgres -Sample 0.1 -PoolSize {pool_size} -RunnerJar $PWD\runner\target\devbuddy-runner.jar" `
  --app-ready-log "demo data:" --app-ready-timeout-s 300 `
  --test-cmd "demo\quickcart-demo\mvnw.cmd -q -f demo\quickcart-demo\pom.xml test"

Then ask: "Can checkout handle 100 users? My target is 500 ms. Should I increase the pool?", and use Test a fix with fix/batch-cart-items.

To prove a branch without a chat (no AI needed): chat --prove fix/batch-cart-items --page "POST /checkout" ... with the same app options. See agent/README.md for every option, exit code and safeguard.

Results (real runs, 27–28 Nov 2026)
Run	Result	DevBuddy's verdict
Step-up, 10 → 100 users	Target (500 ms) missed at 100 users	Target not met
Cause	53 DB calls per checkout (50 × findById)	N+1, measured
Experiment: pool 10 → 50	Faster but above target; DB time per request up	Queue moved, not the cause
Proof: fix/pool-only	1126 → 601 ms, tests 4/4	IMPROVED, above target
Proof: fix/batch-cart-items	1082 → 142 ms (−87%), tests 4/4, same answers	PROVEN

Setup: one laptop; demo shop (Spring Boot + PostgreSQL in Docker); POST /checkout; 10/25/50/100 virtual users, 20 s each. Runs of the same code vary by about 10–15% on one machine (and more when the laptop is busy), so DevBuddy only calls a change real at 20% or more, and always measures before and after back to back.

Backlog

- MANY_DB_CALLS counts database calls only for Java and Node, so many different queries look like an N+1 too. Flask and Django already compare a fingerprint of each query (`CallSites`); do the same for the others.
- Express: checks said that about 75% of the time can't be explained. Those runs used a stand-in PostgreSQL with one connection, so it may be waiting for a connection. Recheck with the real PostgreSQL of the demo apps before changing any rule.
- The breaking point rule needs p95 to more than double and to rise by at least 100 ms with users (50 ms until healthy pages of real apps rose by 68 and 83 ms) or 50 ms in the rate test (`Slowdown`). Both are choices; no false alarm of the rate test was seen on a real app so far.
- A slow first level (an app still warming up) can hide a real breaking point, because every level is compared with it.
- runner: `RateStepUpTest.stopsWhenTheTargetRateWasMeasured` still fails sometimes, but not because of the breaking point rule: the test machine sends some requests late (26 to 500 ms), so the level counts as limited by the test machine. Its scenario missed the target in 3 of 15 runs on 2026-12-23. Its levels last 1 s and have no warm-up; other timing tests can fail the same way on a busy machine.
- runner: `RateLoadGeneratorTest.hitsTheIntendedRateWithinTolerance` can fail when the test machine sends requests late: 31 ms late once in a full run on 2026-12-27, then 6 of 6 runs passed alone. The cause is not proven.
- agent: after a change in runner only, `agent package` can keep the old runner code in `devbuddy-agent.jar`, because Maven reuses the finished jar. Until the build is fixed, delete `agent/target/*.jar` before packaging.
- A measurement on battery now says so for repos opened in the page (Quick Check, all pages, a fix, a setting). Still open: the same for the chat's own Java checks and `devbuddy.yml` runs, for a power-saving mode, and for a busy machine.
- Found on a real app (FlaskBB), still open: a fix can't be tried when the app needs a local settings file that is not in git (only `.env` files and SQLite databases are copied; other files may hold passwords, so this needs a decision).
- Found on CTFd (a real Flask app), still open: "Test a setting" doesn't measure again when runs disagree, as "Test a fix" now does; a project whose tests take longer than 10 minutes needs a shorter test command; on a one-process development server a healthy page (29 to 142 ms with 5 users) can still be called DEGRADED, because the requests wait for each other; and an answer that is the same only because the test data has none of the affected records can't show a wrong fix.
- Found on dribdat, pretalx and wger (real Flask and Django apps), still open: pages behind a login can't be tested (72 of pretalx's pages); real addresses are taken from links on open pages only, so a page nobody links to stays "not tested"; pages whose address is a regular expression can't be opened; a Quick Check of one page uses a real address only when the person types it or picks it from the results of "check all"; tiny pieces of an answer are counted for Flask and Django under WSGI only.
- Proofs of Flask and Django apps count database calls in one short traced start of each copy and measure all times without tracing, which made pages 8-44% slower. Quick Checks of reading pages, "Can it sustain ...?" and the question cards do the same with one more start of the app (two when its code changed since the start) and one login per start with a test login; what comes from the traced start is marked "measured with tracing". Still measured with tracing: "Check all" while the app runs with it, checks of pages that write (sent once only, and said so), and the `devbuddy sustain` command.
- A page that shows the current time: the proof of cloned apps leaves out lines that also changed for the old code. The proof of Java apps runs the old code only once, so there such a line can still look like a change.

Test any Spring app (devbuddy.yml)

"Can my app handle 10,000 users?" without the AI, deterministic, on any Spring Boot app (Maven or Gradle):

    # 1. detect the app and write a commented devbuddy.yml OUTSIDE the app's repo
    java -jar agent/target/devbuddy-agent.jar init ../my-app --out devbuddy.yml
    # 2. read and edit devbuddy.yml: load.targetUsers, load.secondsBetweenClicks, pages (samples for {id}), auth
    # 3. run the test; the HTML report lands in devbuddy-reports/<time>/report.html
    java -jar agent/target/devbuddy-agent.jar test --config devbuddy.yml

The target rate is targetUsers / secondsBetweenClicks (10,000 people clicking every 10 s = 1,000 requests per second). DevBuddy sends requests at a fixed rate per level (25, 50, 100 ... per second, doubling up to the target), counts latency from when each request was due (no hidden queueing), finds the breaking point, and when the target was not reached predicts the rest (Universal Scalability Law, with a range and a confidence). Every number in the report is tagged MEASURED or PREDICTED; in a chat, the evidence guard rejects a predicted number written as measured.

Modes (target.mode): local (DevBuddy builds, starts and stops the app, adds a flight recording and metrics for this start only, each listed in the report with an off switch), attach (the app already runs on this machine), remote (a staging server you own: first `devbuddy verify-host https://staging.example.com`, put the token at /.well-known/devbuddy-verify.txt, then run test with --i-own-this-host).

Safety: GET pages only unless a page is listed in pages.allowWrite (run those only against a test database); DevBuddy never creates, migrates or writes to your database itself. Caps: 2,000 requests per second by default, a time limit per level and in all, and an automatic stop when more than 20% of requests fail for 5 s. Logins come from environment variables only (auth.type header or login-request, ${env:NAME} in the login body) and are never printed or written.

The report: a plain-English answer, the breaking point, a coverage map (database pool, threads, CPU, memory and GC, locks, outside services, errors: fine, problem, or not checked, never guessed), the levels as a table and charts, the prediction with its range, pages tested and skipped (with the reason), whether to fix a setting or buy a bigger server, and the safety facts. One HTML file, no internet needed.

In a chat: `chat --config devbuddy.yml` (local or attach) adds the run_rate_test tool, asked first like every test.

Rehearsal on an app DevBuddy has never seen (Spring PetClinic, 10,000 users): `powershell -File tools/rehearsal/petclinic.ps1` or `sh tools/rehearsal/petclinic.sh`.

Honest limits today
Java / Spring apps only (Python support is next).
The database connection pool is the only setting it can experiment with so far.
Proven on a demo app; trials on real apps start with our first outside user.
A fix must be committed on a git branch to be proven.
Chat step-ups are capped at 200 virtual users; rate tests at 2,000 requests per second by default. On one laptop the test machine itself may become the limit near 1,000 per second; the report says so and points to remote mode.
Remote mode runs with `devbuddy test` only, not in a chat.
Roadmap

Python support → slow outside services, timeouts and thread limits (each with its own experiment) → automatic checks on every pull request, with Jira/Bitbucket integration → predict-then-test interventions and cascading-failure detection.

Team

Team DevBuddy, Amrita Vishwa Vidyapeetham, Chennai. Team lead: M. Roopesh.

© 2026 M. Roopesh. All rights reserved. Source code is shared for Build 2036 judging; no licence is granted to reuse it.