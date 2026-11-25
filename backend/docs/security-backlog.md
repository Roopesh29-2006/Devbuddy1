# Security backlog

Follow-ups found while hardening repository analysis. Not yet scheduled.

## Secret redaction (`redaction/SecretRedactor`)

High-confidence patterns (private keys, AWS key IDs, GitHub tokens, Google API
keys, connection-string passwords) already apply to every file. The key-name
rule currently covers only `.properties`, `.yml/.yaml`, `.json` and `.env`.

1. **Dockerfile `ENV` / `ARG` lines.** `ENV DB_PASSWORD=hunter2` and
   `ENV DB_PASSWORD hunter2` (space-separated form) are not redacted. Add a
   Dockerfile-specific rule for `ENV`/`ARG` with sensitive key names.
2. **XML elements.** `<password>…</password>`, `<secret>`, `<token>`,
   `<apiKey>` and similar (e.g. Maven `settings.xml`, Spring XML config) are not
   redacted. Add an element-name rule for `.xml` files; keep it linear (no
   nested-element regex) and leave `${…}` placeholders alone.
3. **`.toml`, `.ini`, `.conf` files.** Extend the configuration-file rule to these
   formats (`key = "value"`, `key=value`, `[section]` headers), with tests for
   each.
4. **`package.json` dependency versions.** Keys inside `dependencies`,
   `devDependencies`, `peerDependencies` and `optionalDependencies` are package
   names, not secrets; `"jsonwebtoken": "^9.0.0"` currently has its version
   redacted because the key contains "token". Exempt these sections before any
   npm dependency parsing is added.

## GitHub access

5. **Shared server token on the connection path.** Connection-based analysis
   (`repositoryConnectionId`) still calls GitHub with the server-wide
   `GITHUB_TOKEN`, so access is limited only by DevBuddy's ownership checks,
   not by the user's own GitHub permissions. Resolve this when GitHub
   connections are implemented: use the user's own token
   (`github_connections.token_reference`, stored outside the database) for
   every call on that path, and never fall back to the server token for
   private repositories.
6. **Private-repository existence oracle.** One-off URL analysis returns 403
   for a private repository that the server token can see, but 404 for a
   repository that does not exist, so a caller can probe which private
   repositories exist. Handle later, e.g. return the same response for both
   cases or stop using the server token on the one-off path.
   `POST /api/runs` (Build 1) reuses the same public-repository check and
   therefore has the same oracle.

## Error responses

7. **400 responses echo `IllegalArgumentException` messages.**
   `GlobalExceptionHandler` returns the exception message as the error text so
   that our own validation messages (e.g. "Invalid GitHub repository URL")
   reach the client. An `IllegalArgumentException` thrown by a library would
   be echoed the same way and could expose internal details. Replace with a
   dedicated validation exception for our own messages and a generic message
   for everything else.

## Runs (Build 1)

8. **GitHub rate limiting.** `POST /api/runs` makes a synchronous GitHub
   metadata call with the shared server token for every request. One user (or
   a script) can exhaust the server-wide GitHub quota and break analysis for
   everyone. Add a per-user rate limit on Run creation and on one-off analysis,
   handle GitHub's `X-RateLimit-Remaining` / 429 / secondary-limit responses
   with backoff, and surface "try again later" without leaking quota details.
   The per-user cap on unfinished Runs (default 3) limits concurrency, not
   request rate.

## Authentication

9. **JWT remains valid after the user is deleted.** Tokens are only checked
   for signature and expiry; nothing checks that the user still exists, and
   there is no revocation. Build 1 handles it per endpoint: `POST /api/runs`
   returns 401 (the cap lock finds no `users` row) and Run lookups return 404,
   with a test proving no 500. Fix centrally: check the user (or a
   token-version / `tokens_valid_after` column) in `JwtAuthenticationFilter`,
   and add revocation on password change and account deletion.

## Build 2 notes (real runner)

10. **[DONE in Build 2A]** **A runner must only claim its own user's Runs.** Build 1's claim query
    (`RunRepository.lockNextClaimableId`) takes the oldest claimable Run of
    *any* user, which is fine for the in-process fake worker only. A real
    runner (user's machine or sandbox) must authenticate with a runner token
    tied to one user, and claim, heartbeat and advance only Runs whose
    `owner_user_id` matches that user; `runner_id` must come from the
    server-side token, never from the request body. Needs an
    `owner_user_id` filter (and index) on the claim query and tests that
    runner A cannot claim, heartbeat or advance user B's Run.

## Runner keys (Build 2A)

11. **Key expiry and cleanup.** `runner_keys.expires_at` exists and is
    enforced, but nothing sets it: `POST /api/runner-keys` takes only a name
    (no `expiresInDays` in 2A). Revoked and expired keys stay listed forever
    and there is no delete. Add an optional expiry on creation (and perhaps a
    default maximum lifetime), a delete or cleanup for keys revoked or expired
    longer than N days, and a note in the list response when a key is close to
    expiry.
12. **Throttle failed runner-key authentications at deployment.** Every
    well-formed `Bearer dbr_...` triggers one indexed lookup by hash.
    Guessing a 256-bit key is infeasible, but a flood of well-formed fake keys
    still costs one database query each. Malformed keys are already refused
    before any lookup. At deployment, add per-IP rate limiting of 401s on
    `/api/runner/**` (reverse proxy or a filter) and alerting on spikes.
13. **Fail a revoked key's active Runs immediately.** Revoking a key blocks
    its next request at once, but a Run it holds (ANALYZING, later TESTING /
    INVESTIGATING) is only failed by the reaper once the heartbeat goes stale
    (`devbuddy.runner.heartbeat-timeout-ms`, 30 s). On revoke, fail every
    active Run whose `runner_id` starts with `<keyId>:` through
    `RunStateMachine.transition` with reason "runner key revoked", in the
    revoke transaction.

## Runner keys (Build 2A)

11. **Runner key expiry and cleanup.** `runner_keys.expires_at` is enforced
    (an expired key gets 401) but nothing sets it: `POST /api/runner-keys` takes
    only a name, by decision for 2A. There is no cleanup job either, so revoked
    and expired keys stay in the table and in `GET /api/runner-keys` forever.
    Add an optional expiry on creation (and perhaps a default maximum
    lifetime), and a scheduled cleanup (or delete endpoint) for keys revoked or
    expired longer than N days.
12. **Throttle failed runner-key authentication at deployment.** Malformed
    keys are refused before any database lookup, but every well-formed
    `Bearer dbr_...` costs one indexed lookup by hash. Guessing a 256-bit key
    is infeasible, yet a flood of well-formed fake keys still loads the
    database. At deployment, rate-limit 401s on `/api/runner/**` per client IP
    (reverse proxy or filter) and alert on spikes.
13. **Fail a revoked key's active Runs immediately.** Revoking a key blocks
    its next request at once, but an active Run it holds is only failed by the
    reaper once the heartbeat goes stale (`devbuddy.runner.heartbeat-timeout-ms`,
    30 s). On revoke, fail every active Run whose `runner_id` starts with
    `<keyId>:` through `RunStateMachine.transition` with reason
    "runner key revoked", in the revoke transaction, instead of waiting for
    the reaper.
14. **Lease token per claim (Build 2B).** The instance id is chosen by the
    runner and is not a credential, so anything holding the key can act as
    any instance, and a restarted process that reuses an instance id can keep
    driving the old Run. Claim should return a random lease once, store only
    its hash on the Run (`runs.lease_hash`, new migration) and require it on
    every later per-Run call. With the lease, the instance header becomes a
    label for logs.
15. **Retire server-side repository fetching (local-first model).** In the
    runner flow the server never fetches the repository: `repoUrl` in the
    claim response is an identifier only. Retire `POST /api/repository/analyze`
    and server-side repository snapshots. Items 5 (shared server token), 6
    (private-repository existence oracle) and 8 (GitHub rate limiting) mostly
    go away with them.
16. **Approved-plan integrity (Build 2B).** The runner must execute exactly the
    plan the user approved, i.e. the server's stored copy (fetched at TESTING
    claim), never its own local version. Plans whose commands were redacted
    (`redactedFields` lists `recipe.buildCommand` / `recipe.startCommand`)
    cannot run as stored: before TESTING the secret must move to an
    environment variable (named in `envVarNames`) and the plan be re-reported.

## Runner (Build 2B-0a, `runner/`)

17. **Full time-of-check/time-of-use protection.** `PathGuard` checks each path
    during the scan and `MarkerReader` re-checks a marker (no-follow attributes,
    size) and opens it with `NOFOLLOW_LINKS` at read time, but a file or a parent
    directory can still be swapped between those steps. Full protection needs
    handle-relative opens (`openat`/`O_NOFOLLOW` per path segment on POSIX,
    handle-based checks on Windows) or verifying the opened handle's file id
    against the scanned one.
18. **Hard links inside a scanned folder.** A hard link looks like an ordinary
    regular file, so the no-follow checks cannot see it; a hard link to a file
    outside the repository (e.g. a user's secrets file) would be listed and, if
    it has a marker name, read. Consider skipping regular files with a link
    count > 1 (`unix:nlink` on POSIX, `GetFileInformationByHandle` on Windows),
    at least for marker files.
19. **Windows reserved file names.** Paths with segments such as `CON`, `PRN`,
    `AUX`, `NUL`, `COM1`-`COM9`, `LPT1`-`LPT9` (with or without an extension),
    or ending in a dot or space, can refer to devices or a different file on
    Windows. A git listing from a repository created on another OS can contain
    them. Reject such segments in `PathGuard.lexical` on Windows with a
    dedicated warning, and add tests.

## Runner code graph (Build 2B-0c, `runner/`)

20. **Relate native: check-to-load window (DLL replacement).** `ai.relatedb:relate` 1.2.0
    loads any regular file at its cache path without hashing it. `RelateNative` closes the
    main hole: it pins the SHA-256 of each bundled native, writes the native to a runner-owned
    cache directory and re-hashes it before the first `Database.open`, and refuses
    `RELATE_LIB`. A process running as the same user can still replace the file between that
    check and Relate's `Native.load`, and could also edit the runner jar or the JDK. Full
    protection needs Relate to verify the bytes it loads (ask upstream for a hash check in
    `NativeLoader` or a load-from-verified-path API), or loading from a directory only the
    runner can write (per-user ACLs / 0700 created with an owner check). Re-check the pins and
    the cache layout on every Relate upgrade (`RelateNativeTest` fails the build if they drift).

## Runner angiogram (Build 2B-1a, `runner/` `angio`)

21. **Loopback guard: resolve-to-connect gap.** `LoopbackGuard` resolves `localhost` and
    requires every address to be loopback, but `HttpClient` resolves the name again when it
    connects. A hosts-file change in between (by a process running as the same user) could
    point the load elsewhere. Close it by connecting to the checked address (an IP literal with
    a `Host: localhost` header) instead of the name.
22. **Agent jar: check-to-launch window.** `start-demo.ps1` runs `verify-agent` and then starts
    `java -javaagent:<jar>`. A process running as the same user could replace the jar in
    between. The same applies to `otel.yaml` (it decides which classes are instrumented and
    where traces go). Fix: copy the verified jar into a fresh directory only the runner can
    write and launch from there, or have the launcher hash the exact file it hands to the JVM.
23. **Trace files may contain sensitive data.** The agent records SQL statement text (values
    masked by the agent's sanitizer), URL paths, host name, process command line and Java
    runtime details in `traces.jsonl`. The runner never reads or echoes those attributes, but
    the files stay in `%LOCALAPPDATA%\DevBuddy\angio\` until deleted. Before anything is
    uploaded: an allowlist of span attributes, a retention limit and a delete command.
24. **The agent runs inside the user's app with full rights.** It is the pinned official release
    (hash-checked), but it is still a large third-party jar loaded into the app under test. Only
    the angiogram may use it, only against local apps, and every version bump repeats the
    GitHub + Maven Central hash check (`OtelAgentTest` keeps the script and Java pins equal).

## Runner angiogram: demo Postgres (Build 2B-1b-1, `tools/angio/start-demo.ps1 -Db postgres`)

25. **The demo Postgres password is visible locally while it runs.** It is never printed,
    written or committed. But anyone who can use Docker on this machine can read it with
    `docker inspect devbuddy-quickcart-pg` (it is in the container's environment), and a
    process running as the same user can read the app's environment (`DEMO_PG_PASSWORD`). This
    is acceptable for a throwaway, loopback-only demo database with no real data. Don't reuse
    the pattern for anything that holds real data (use Docker secrets / `POSTGRES_PASSWORD_FILE`
    on a tmpfs instead).
26. **The loopback port is reachable by every local process.** `127.0.0.1:55432` keeps the
    database off the network, but any process on this machine can connect. It still needs the
    password, which only exists for the container's lifetime.
27. **The Postgres image digest is bumped by hand.** `start-demo.ps1` pins
    `postgres:18.7-alpine3.24@sha256:0115267a...`. Security fixes in newer 18.x images arrive
    only when someone re-checks with `docker buildx imagetools inspect` and updates the tag and
    the digest together. Re-check before each demo-related release.

## Runner angiogram: measurements on the map (Build 2B-1b-2, `angio map`)

28. **The graph file now holds measurements and may be committed.** Only allowlisted fields are
    stored. Run id = folder name (checked against `\d{8}-\d{6}-[0-9a-f]{6}(-users-\d{3})?`), kind,
    counts, times, shares, the agent version and unmatched shares by span kind. No paths, host
    names, SQL text, span names, user names or command lines. `SpanMatcher.read` never reads other
    attributes (`forbiddenAttributesNeverReachTheRecord`, and
    `forbiddenAttributeValuesReachNeitherTheGraphNorTheOutput` with canaries in SQL, host, user,
    user agent and command line). Timing data can still reveal how a system is built and how
    fast it is: treat a committed graph with runs as you would a benchmark result.
29. **`angio map` writes next to the graph file.** It creates a temp copy in the graph's folder
    and replaces the original. The graph path is the user's choice, as for `scan --graph`. The
    run folder must be inside the DevBuddy data folder, with no links or junctions on the way
    (`aLinkedRunFolderIsRefused`; on Windows machines without symlink rights that test is
    skipped).
30. **A replace failure keeps the original.** If another process holds the file (Windows), the
    move fails, the temp copy is deleted, and the message carries no path or graph content
    (`aFailedReplaceLeavesTheOriginalAndNoTempFile`, `aGraphOpenElsewhereIsEitherReplacedOrLeftUntouched`).
31. **`load-summary.json` is trusted for the fixed fields only.** It is capped at 1 MB. Only
    endpoint, users, duration, start time, requests, errors, latency avg/p95, sample ratio and
    agent version are read. `baseUrl` is never copied. A hand-edited summary can still store
    wrong numbers (not a confidentiality risk). The start time and agent version are pattern-
    checked before storing.

## Runner angiogram: the connection pool (Build 2B-1b-3)

32. **`live\demo-start.json` is trusted input for two labels only.** `LiveSettings` reads at most
    64 KB, no links, and only `db` (h2|postgres), `sampleRatio` (0.001-1.0), `poolSizeOverride`
    (1-200) and `poolEnvOverride`. Anything else is ignored with a warning. A local process that
    can write the data folder could mislabel a run (wrong pool size in the text), not leak data.
33. **The pool override is runtime only.** `-PoolSize` reaches the app as a command-line Spring
    property for that start. No repository file is edited, and `scan` never reads it. With
    `-Db postgres` it is capped at 90 so the throwaway container (100 connections) keeps headroom.
34. **The dyed Hikari method is a fixed constant.** `com.zaxxer.hikari.HikariDataSource[getConnection]`
    comes from `GraphRules`/`DyeAim`, not from the repo, and is added only when the scan found a
    HikariCP pool. Its spans carry only `code.namespace`/`code.function`, which are already on the
    span allowlist. No connection URL, user or pool name is read.
