# DevBuddy runner — `scan`, `ask` and `angio` (Builds 2B-0a, 2B-0b-1, 2B-0b-2, 2B-0c, 2B-1a, 2B-1b-1, 2B-1b-2, 2B-1b-3)

> **Quick start: run the angiogram demo.** See [Demo, end to end](#demo-end-to-end-windows-powershell):
> scan the QuickCart demo, start it with `tools\angio\start-demo.ps1` (H2, or `-Db postgres`
> for a real database), then `angio measure` or `angio stepup` from a second window.

The runner runs on the user's machine and reads their repository locally; the DevBuddy server
never sees code. It scans a repository and writes `facts.json`, a
deterministic description of which stacks it contains, of VERIFIED config facts read from
Maven and Spring Boot files (2B-0b-1), and of the HTTP endpoints, entry point and env var names
read from Java source (2B-0b-2). It also builds a code graph of the user's Java code and can
write it to a local Relate file, which `ask` answers questions from (2B-0c). `angio` (2B-1a)
load-tests one endpoint of an app running on this machine and measures it. The runner does
**not** contact the server, Gemini or Docker. `scan` and `ask` use no network; `angio measure`
sends HTTP only to loopback addresses. It never executes anything from the repository.

```
runner/mvnw package
java -jar runner/target/devbuddy-runner.jar scan <repoPath> [--out facts.json] [--graph graph.rl]
        [--max-depth N] [--max-files N] [--max-marker-bytes N]
java -jar runner/target/devbuddy-runner.jar ask <graph.rl> uses|needs|impacted-by <NAME>
java -jar runner/target/devbuddy-runner.jar ask <graph.rl> trace <METHOD> <PATH>
java -jar runner/target/devbuddy-runner.jar ask <graph.rl> runs
java -jar runner/target/devbuddy-runner.jar ask <graph.rl> hotspots <METHOD> <PATH> [--run <id>|latest]
java -jar runner/target/devbuddy-runner.jar angio aim|measure|stepup|map|verify-agent ...   (see "angio" below)
```

Without `--out`, the JSON goes to stdout. A one-line summary and warning codes go to stderr.

`runner/mvnw install` also installs `devbuddy-runner:lib` (the runner's own classes, unshaded) for
the chat agent in `agent/` (see `agent/README.md`). The runner never depends on the agent.

| Exit | Meaning |
|---|---|
| 0 | success (warnings allowed) |
| 2 | usage error (including `--graph` inside the scanned repository, or not ending in `.rl`) |
| 3 | `repoPath` is not a readable directory |
| 4 | output (facts or graph) could not be written, or the `--graph` directory does not exist |
| 1 | unexpected internal failure |

## What `scan` does

1. **List files.**
   - **Primary source:** `git -C <root> ls-files --cached --others --exclude-standard -z`. This respects `.gitignore` and includes untracked, non-ignored files.
   - **Fallback (`fileSource: "walk"`):** a directory walk that never follows links. It is used when the root is not a git repo, git is missing, git times out (10 s), or git fails (for example with "dubious ownership"). The walk raises a `NOT_A_GIT_REPO` or `GIT_UNAVAILABLE` warning.
2. **Check every path, from either source.**
   - Paths must stay inside the root. `..`, absolute paths and drive letters are rejected → `PATH_OUTSIDE_ROOT`.
   - Symlinks, junctions and paths through linked directories are never followed → `SYMLINK_SKIPPED`.
   - A directory listed by git (a submodule) → `SUBMODULE_SKIPPED`.
   - Tracked files that were deleted are dropped silently.
3. **Skip** these directories in both modes, even if they were committed: `.git node_modules target build dist out .next .nuxt vendor .venv venv __pycache__ .gradle .idea .vscode coverage`. They are listed in `scan.dirsSkipped`.
4. **Git info:** `git rev-parse HEAD` and `git status --porcelain` (5 s each). A dirty working tree raises `UNCOMMITTED_CHANGES` and is analyzed as it is. No other git commands are ever run. git runs with `core.fsmonitor=false` and `GIT_OPTIONAL_LOCKS=0`, so it starts no hook programs and takes no locks.
5. **Detect stacks** from marker files (rule table below), confirm them by reading those marker files, and assign roles and a test target.
6. **Flag secret files.** `.env` and `.env.*` (except `.env.example`, `.env.sample`, `.env.template`) raise `SECRET_FILE_PRESENT` with the **path only**.
7. **Extract config facts** for every backend `java-maven` stack (see "Config facts" below).
8. **Read Java source facts** for the same modules: endpoints, entry point, env var names in code (see "Source facts" below).
9. **Build the code graph** of the same modules (see "Code graph" below). With `--graph`, write it to that Relate file before writing `facts.json`.

## What is never read

- **Secret files** (`.env`, `.env.*`): never opened.
- **Contents:** only marker files (`package.json`, `pom.xml`, `requirements.txt`, …) and the content allowlist in `RuleTable.CONTENT_FILES` are read, at most 2 MB each, without following links, all through `MarkerReader`. Larger files get `sha256: null` and a `FILE_TOO_LARGE` warning. The allowlist is `application.{yml,yaml,properties}` and `application-*.{yml,yaml,properties}` directly in a `src/main/resources/` directory, plus `Dockerfile` and `.java-version` anywhere, plus `*.java` anywhere below a `src/main/java/` directory (`RuleTable.isJavaSource`; never a path with a `src/test` segment pair). Java sources are read once per pass and not cached.
- **Test sources** (`src/test/**`): never read.
- **Secret values:** a config value under a secret-looking key (`password|passwd|secret|token|api[-_]?key|private[-_]?key|credential`, case-insensitive) is dropped inside the reader. It is never stored, hashed, logged or put in an exception; only the key name, path and line are reported (`LITERAL_SECRET`).
- **Python entry files** (`main.py`, `manage.py`, …): checked by name only, never read. `setup.py` is read as text and never executed.
- **Output:** no file contents, no git output, and no absolute paths appear in facts.json or in the logs.

## Limits

| Limit | Default | Flag | Warning |
|---|---|---|---|
| directory depth below root | 12 | `--max-depth` | `DEPTH_LIMIT_HIT` |
| files | 20000 (first N by path) | `--max-files` | `FILE_LIMIT_HIT` |
| marker file size (also each Java source) | 2 MB | `--max-marker-bytes` | `FILE_TOO_LARGE` |
| Java sources parsed (both passes together) | 2000 | — | `SOURCE_LIMIT_HIT` |
| Java sources parsed for the code graph (its own pass) | 5000 | — | `GRAPH_LIMIT_HIT` |
| `ask`: calls followed from a handler | 25 | — | `depthLimitReached` in the answer |
| `ask`: answers | 1000 | — | `truncated` in the answer |

When a limit is hit, the scan continues with what it has. Hit limits are listed in `scan.limitsHit`.

## Rule table

Within one ecosystem the first matching rule wins (so `nextjs` beats `node`). Rules of different ecosystems in the same directory are **all** kept.

| rule | ecosystem | kind | markers |
|---|---|---|---|
| nextjs | node | nextjs | `package.json` AND `next.config.(js\|mjs\|ts)` |
| node | node | node | `package.json` |
| maven | jvm-maven | java-maven | `pom.xml` |
| gradle | jvm-gradle | java-gradle | `build.gradle(.kts)` \| `settings.gradle(.kts)` |
| python | python | python | `pyproject.toml` \| `requirements.txt` \| `Pipfile` \| `setup.py` |
| go | go | go | `go.mod` |
| ruby | ruby | ruby | `Gemfile` |
| php | php | php | `composer.json` |
| rust | rust | rust | `Cargo.toml` |
| dotnet | dotnet | dotnet | `*.csproj` \| `*.sln` |

**Folding**
- A match folds into the nearest ancestor match of the same ecosystem only if both have the **same kind**. It becomes a member (for example, Maven modules).
- Otherwise it is a separate stack, and `parent` is that ancestor's stack id. With no same-ecosystem ancestor, `parent` is null.

**Confirmation and roles**

| kind | how it is confirmed | role |
|---|---|---|
| node | (`scripts.start` \| `scripts.dev` \| `main`) AND a server dependency (express, fastify, koa, @nestjs/core, @hapi/hapi, hono, @adonisjs/core, sails) | backend |
| node | no server dependency but a frontend dependency (vite, react-scripts, @angular/core, vue, svelte, @sveltejs/kit, nuxt) | frontend |
| node | anything else | tooling (unconfirmed) |
| python | an entry file in the same directory (main.py, app.py, manage.py, wsgi.py, asgi.py), OR a web framework token in the markers (django, flask, fastapi, starlette, sanic, tornado, aiohttp, quart, litestar) | backend |
| python | neither | tooling |
| nextjs | always confirmed | frontend |
| others | the marker alone confirms | backend |

Further role rules:
- An unparseable marker → `confirmed: false`, role tooling, `MARKER_UNPARSEABLE`.
- A too-large marker → `confirmed: false`, `confirmReason: MARKER_TOO_LARGE`.
- **Auxiliary** overrides every other role: it applies when a segment of the stack path is `examples`, `example`, `samples`, `docs`, `test`, `tests`, `fixtures`, `scripts` or `benchmarks`.

**Test target**

| Stacks | status | reason |
|---|---|---|
| exactly one backend | KNOWN | `SINGLE_BACKEND` |
| no backend, exactly one frontend | KNOWN | `ONLY_STACK` |
| more than one backend | UNRESOLVED | `MULTIPLE_BACKENDS` |
| no backend, more than one frontend | UNRESOLVED | `MULTIPLE_FRONTENDS` |
| only tooling or auxiliary stacks | UNRESOLVED | `NO_TESTABLE_STACK` |
| no stacks at all | UNRESOLVED | `NO_STACK_DETECTED` |

Tooling and auxiliary stacks are never targets. When there are no stacks but there is a `Dockerfile`, the scan raises `DOCKERFILE_ONLY`.

## Config facts (2B-0b-1)

Plain Java, no Spring, and nothing is executed: no `mvn`, no `java`, no network. XML is parsed by `SafeXml` (SAX with line numbers; DOCTYPE rejected, no external entities or DTDs, no XInclude; the same settings as the backend `MavenManifestParser`). YAML uses the SnakeYAML node API (`compose`, never object construction) with tight `LoaderOptions` (aliases ≤ 10, depth ≤ 20, code points ≤ file size, no recursive or duplicate keys) and at most 10 000 entries. Every parser failure becomes a warning with fixed text; parser messages, which can quote file content, are never kept.

**Maven** (every module of the stack that does not have `pom` packaging):
- **Parent chain:** `relativePath` (default `../pom.xml`; a directory means `dir/pom.xml`; `<relativePath/>` means remote) is followed only among scanned files and only when `groupId:artifactId` matches, at most 10 hops. Leaving the repo stops with `PARENT_OUTSIDE_REPO`; an explicit path to nothing gives `PARENT_NOT_FOUND`.
- **`java.version`**, highest first: `maven-compiler-plugin` `<configuration>` `release`/`source`/`target` (module or local parent `build/plugins`, never `pluginManagement`) > `maven.compiler.release` > `maven.compiler.source`/`target` > `java.version`. Properties merge module > local parents > the Boot parent layer. A release beats any source/target. Losers are listed in `overridden`. `${x}` resolves only through properties that were read. `1.8` becomes `8`. Source and target that disagree give CONFLICT. A remote non-Boot parent gives UNRESOLVED unless the plugin config or a local `maven.compiler.release` decides.
- **Boot parent layer** (`BootDefaults`, verified against local starter-parent POMs): 3.0 sets `java.version` 17 with `source`/`target = ${java.version}`; 3.2, 3.5, 4.0 and 4.1 set `java.version` 17 with `release = ${java.version}`. A value that comes only from this layer is DEFAULTED. Boot 2.x, 3.1, 3.3, 3.4 and other unverified versions give UNRESOLVED.
- `spring.boot.version` (starter parent and/or an imported `spring-boot-dependencies` BOM; if they disagree: UNRESOLVED, both cited), `dependency` (`g:a[:version]`, test scope excluded), `service` (POSTGRESQL, MYSQL, MARIADB, H2, MONGODB, REDIS, KAFKA, RABBITMQ), `app.module` (own `spring-boot-maven-plugin`: `boot-plugin-declared`; a `jar` child inheriting it from a local parent's `build/plugins`: `boot-plugin-inherited`) and `entry.mainClass` (only from the plugin's `<mainClass>`).

**Spring config** (app modules only; profile `default` or the file/document profile):
- `.properties` > `.yml` > `.yaml`, and a later document wins; losers are listed in `overridden`. Facts: `server.port`, `server.servlet.context-path`, `management.endpoints.web.base-path`, `management.server.port`, `management.server.base-path`.
- `${NAME}` / `${NAME:default}` with `NAME` matching `[A-Z][A-Z0-9_]*` gives an `env.NAME` fact (`required` when any use has no default; `default` withheld for secret-looking keys or names). `${PORT:8080}` gives value `8080`, DEFAULTED, `envVar: PORT`. A dotted or lowercase name is a property reference, so the fact is UNRESOLVED.
- `spring.datasource.url` is rebuilt from `jdbc:<kind>://host[:port]/db` or `jdbc:h2:mem:name` (user info and parameters dropped). Anything else is UNRESOLVED and never echoed. A literal password in user info or parameters raises `LITERAL_SECRET`. `spring.datasource.kind` comes from the scheme.
- With `spring-boot-starter-actuator`: `health.path` = base-path (default `/actuator`) + `/health`, and `health.effectivePath` = context-path + base-path + `/health`, or `management.server.base-path` + base-path + `/health` when `management.server.port` is set. Every line used is cited, along with the dependency line.

**Runtime JDK** (app modules): the final stage `FROM eclipse-temurin|openjdk|amazoncorretto:NN` of the nearest `Dockerfile`, and the nearest `.java-version` (module dir, stack root, repo root). A runtime older than the compile level gives CONFLICT ("runtime older than compile level"). An equal or newer runtime is cited as `jdk-runtime-compatible`. A runtime never fills an UNRESOLVED java.version; it is only cited (`jdk-runtime-unverified`).

## Source facts (2B-0b-2)

JavaParser (`javaparser-core`, language level JAVA_21) parses source text only; nothing is compiled, resolved or run. Every parser problem or exception becomes `SOURCE_UNPARSEABLE` with fixed text plus path and line; parser messages, which can quote source, are never kept. One file is parsed at a time and only small summaries (names, lines, literal paths) are kept, never syntax trees or file bytes.

**Which files.** `*.java` under `src/main/java/` of every backend `java-maven` module (not `pom` packaging).
- **Pass 1** parses files whose text contains `@RestController`, `@Controller`, `Mapping`, `SpringBootApplication`, `@Value` or `getenv` (or the fully qualified annotation names). Files are never chosen by name.
- **Pass 2** parses only files that mention, as a whole word, a constant name a mapping path references, and that may declare a String constant (`String` with `static` and `final`, or `interface`).
- Both passes share the 2,000-parse limit (pass 1 first, in path order). A constant that depends on a constant in a third file not parsed by either pass does not resolve.

**Endpoints.**
- A controller is a class annotated `@RestController` or `@Controller` (simple or fully qualified name), nested classes included. The handler is `package.Outer.Inner.method`.
- `@GetMapping`/`@PostMapping`/`@PutMapping`/`@DeleteMapping`/`@PatchMapping` and `@RequestMapping(method = ...)`. Class-level and method-level methods are united (as Spring combines them); none at all gives `ANY`. HEAD, OPTIONS and TRACE keep their names. A method expression that is not a `RequestMethod` constant gives `ANY`, UNRESOLVED, "request method not resolvable".
- `value`/`path` arrays: N paths x M methods. A missing or empty path means the class path. `value` and `path` both set and different: UNRESOLVED.
- A path is a literal, or a constant (`BAR`, `Foo.BAR`, `com.x.Foo.BAR`) that resolves to exactly one `static final String` (or interface String field) in the parsed sources, initialised with literals and such constants joined by `+` (at most 10 levels, no cycles). Names are looked up in Java's order: member types in scope, single-type imports, same package, on-demand imports, fully qualified; static imports for bare names. Each constant line used is cited (`path-constant`). Anything else gives `path: null`, UNRESOLVED, `rawPath` = expression text (control characters removed, at most 200 chars), reason "path is not a literal or resolvable constant".
- Joining: `server.servlet.context-path` of the default profile (only when KNOWN), then the class path, then the method path. Split on `/` outside `{...}`, empty segments dropped, one leading `/`, no trailing `/`; `/` alone stays `/`. A library module uses the context path of its stack's only app module. A context path that is set but not KNOWN, or that cannot be attributed to one app, gives no prefix and the reason "context path unknown" (status stays KNOWN).
- `pathVariables`: `{id}`, `{id:regex}` and `{*id}` give `id`, in order, without repeats; the path keeps the text as written.
- Evidence: the class line (`controller-class`: the class `@RequestMapping`, else the controller annotation), the method line (`handler-mapping`), constant lines (`path-constant`) and the context-path line (`context-path`).
- Exact duplicates (same method, path, handler) are merged. Same method and path with different handlers: both kept, and `DUPLICATE_ENDPOINT` (key `"GET /path"`) on every handler after the first.

**Not covered** (`ENDPOINTS_NOT_COVERED`, and `endpointsComplete: false`): text `RouterFunction` or `@Path(`; mapping annotations on an interface; a controller that extends or implements a type and declares no mappings; Kotlin sources (`.kt` below `src/main/`, one warning per module, never read); any other backend stack (Node, Python, Gradle, ...).

**`endpointsComplete`** is true only when at least one backend Maven module was analysed and none of these happened: a not-covered case, an endpoint candidate that failed to parse, a too-large or unreadable source, or `SOURCE_LIMIT_HIT`.

**Entry point** (`entry.mainClass`, app modules): classes annotated `@SpringBootApplication` that declare `public static void main(String[])` (or `String...`), cited as `spring-boot-application-annotation`.

| POM plugin `mainClass` | annotated classes | result |
|---|---|---|
| none | 0 | UNRESOLVED, "no @SpringBootApplication class with main() found" |
| none | 1 | KNOWN |
| none | 2+ | CONFLICT, "multiple @SpringBootApplication classes" |
| KNOWN | 0 | unchanged (the plugin decides) |
| KNOWN | 1, same class | KNOWN, evidence merged |
| KNOWN | 1, different | CONFLICT, "plugin mainClass and @SpringBootApplication class differ" |
| KNOWN | 2+ | CONFLICT (the POM class is added as a candidate if it differs) |
| UNRESOLVED | 1+ | stays UNRESOLVED, annotated classes cited |

**Env var names in code** (all backend Maven modules):
- `@Value("${NAME}")` / `@Value("${NAME:default}")` (rule `value-annotation`; SpEL `#{...}` skipped) works like a config placeholder: no default makes the variable required; a default on a secret-looking name is withheld.
- `System.getenv("NAME")` (also via a static import of `java.lang.System.getenv`; rule `system-getenv`) adds evidence and never changes `required`. A variable seen only through getenv gets `required: false` and `reason: "read via System.getenv; the code may handle absence"`.
- Only `[A-Z][A-Z0-9_]*` names are env vars. `System.getenv(<not a literal>)` and `System.getenv()` give `ENV_NAME_COMPUTED` with path and line.

## Code graph (2B-0c)

The graph says which endpoints reach which methods, datastores, external services and settings. Rules detect; nothing is guessed. An edge that may or may not happen is `POSSIBLE`, never presented as certain. Every scan rebuilds the graph from scratch (no incremental update). Nothing the user edits is stored in it.

**Sources.** Its own pass parses every `*.java` below `src/main/java/` of the backend Maven modules: the same allowlist, `PathGuard` + `MarkerReader`, one file at a time, at most 5,000 files (`GRAPH_LIMIT_HIT`). Only small summaries are kept: names, types as written, lines and counts. No string literals, expression text or `@Value` defaults are kept, only the env-style placeholder names. Parser messages are never kept. JavaParser runs without a symbol solver or classpath.

**Model** (Cypher labels). Every node and edge has `rule` and `evidence`, a JSON string of `[{rule, path, line, commitSha, sha256}]`.

| Node | Properties | From |
|---|---|---|
| `Endpoint` | `method`, `path` (null when UNRESOLVED), `handler`, `module`, `status`, `beyondDepthLimit` | the endpoint facts |
| `Method` | `fqn` (`pkg.Class.name(ParamType,...)` as written), `name`, `class`, `file`, `line` | user source; inherited repository methods as `Repo.name(..)` |
| `Datastore` | `kind` (POSTGRESQL, MYSQL, MARIADB, H2, MONGODB, REDIS) | service facts, or the rules below |
| `ExternalService` | `kind` (STRIPE, KAFKA, RABBITMQ, HTTP_OUT) | service facts, or the rules below |
| `Setting` | `name` | env var facts |
| `GraphInfo` | `storeVersion`, `complete`, `unresolvedCalls`, `nodes`, `edges` | one per graph (not counted in `facts.graph`) |

Edges: `(Endpoint)-[:HANDLED_BY]->(Method)`, `(Method)-[:CALLS {certainty}]->(Method)`, `(Method)-[:USES {certainty}]->(Datastore|ExternalService)`, `(Method)-[:NEEDS]->(Setting)`. Repeated calls from one method to the same target are one edge with every call line as evidence; the strongest certainty wins. Cycles are stored as they are.

**Calls** (`CallResolver`). Only calls whose target is user code (classes declared in the scanned sources) become `CALLS` edges.
- The receiver type comes from, in Java's scoping order (a local or parameter hides a field):
  - `this.m()` or `m()`: the same class, then its user superclasses, then enclosing classes, then static imports.
  - `super.m()`: the superclass.
  - A field: its declared type, also when the field is set from a constructor parameter.
  - A method parameter or a local variable with a declared type.
  - A static call `Type.m()` or `a.b.Type.m()`.
- Unresolved, counted in `graph.unresolvedCalls`, no edge: a `var` receiver, a call on a call result (`a.b().c()`), an untyped lambda parameter, and anything else.
- Calls in constructors, initializers, anonymous classes and local classes are not followed. `new X()` is not a call.
- Targets match by method name and argument count (varargs: at least the fixed count). Several overloads match: `POSSIBLE` to each (rule `call-overload`).
- Interface or abstract receiver:
  - The method has a body (a default method, or a concrete method of an abstract class): `CERTAIN`.
  - Otherwise: `POSSIBLE` to that method in every concrete user implementation, found transitively (rule `call-implementation`; evidence adds the `implements`/`extends` line).
  - No implementation: unresolved.
- Spring Data repositories are implemented by Spring, so calls on them are `CERTAIN` (rule `call-repository`). An inherited method (`findById`, `save`, ...) becomes one synthetic `Method` per called name, cited at the `extends` line.

**USES and NEEDS** (data tables in `GraphRules`):

| Rule | Edge |
|---|---|
| A user interface extending `JpaRepository`, `CrudRepository`, `ListCrudRepository` or `PagingAndSortingRepository` (directly or through user interfaces; a fully qualified name must be below `org.springframework.data.`) | each of its methods `USES` the relational Datastore of the service facts of its stack: one → `CERTAIN`; several → `POSSIBLE` to each; none → no edge and `GRAPH_DATASTORE_UNKNOWN`. Evidence: the `extends` line + the dependency line. |
| `MongoRepository` | `USES` MONGODB (`CERTAIN`) |
| A call on `RedisTemplate`, `StringRedisTemplate` or `ReactiveRedisTemplate` | `USES` REDIS |
| A call on a type below `com.stripe.` (single import, a sole on-demand import, or written fully qualified) | `USES` STRIPE |
| A call on `KafkaTemplate` / `RabbitTemplate` | `USES` KAFKA / RABBITMQ |
| A call on `RestTemplate`, `RestClient` or `WebClient` | `USES` HTTP_OUT |
| A method reads a field with `@Value("${NAME...}")` (on the field, or on a constructor parameter assigned to it), or calls `System.getenv("NAME")`, and `NAME` is an env fact | `NEEDS` Setting NAME. Evidence: the `@Value` line + the read line, or the getenv line. |

Spring type names match by simple name. When the fully qualified name is known it must be the Spring one, and a user class with the same name wins. Library calls that no rule covers are ignored.

**Not covered** (`GRAPH_NOT_COVERED` per file, `graph.complete: false`): source text containing `@Async`, `@EventListener`, `@TransactionalEventListener`, `ApplicationEventPublisher`, `@Scheduled`, `@Aspect`, `java.lang.reflect`, `Method.invoke` or `.invoke(`, because these create calls the graph cannot see. Kotlin sources (one warning per module) are also not covered. `graph.complete` is also false after `GRAPH_LIMIT_HIT`, for a source that was too large, unreadable or unparseable, and when no backend Maven module was analysed.

**The graph file** (`--graph <file.rl>`): written only to the given path, which must end in `.rl`, must lie outside the scanned repository (exit 2), and must be in an existing directory (exit 4). Without `--graph`, nothing is written. The graph is built in a temp file `.<name>.<random>.tmp.rl` in the same directory, in one transaction, and then moved over the target atomically. A failure rolls back, deletes the temp file and leaves the previous graph untouched, and the scan then exits 4 without writing `facts.json`.

**Relate native library.** `ai.relatedb:relate` 1.2.0 bundles its native library and extracts it to a cache. Relate itself loads any regular file already at the cache path without checking its hash. The runner therefore verifies it first (`RelateNative`):
- It points `relate.native.cache` at a runner-owned directory (`%LOCALAPPDATA%\DevBuddy\relate-native`, `~/Library/Caches/DevBuddy/relate-native`, or `$XDG_CACHE_HOME`/`~/.cache` + `DevBuddy/relate-native`; tests use `target/relate-native` via `-Ddevbuddy.native.dir`).
- It checks the bundled native against a SHA-256 pinned in the runner.
- It writes the native to exactly the path Relate loads from (temp file + atomic move), unless a file with the pinned hash is already there.
- It hashes that file again before the first use.
- It refuses to run when `RELATE_LIB` (Relate's override) is set.
- `RelateNativeTest` fails the build if a Relate upgrade changes the pins or the cache layout.
- **Remaining risk:** a process running as the same user could swap the file between the check and Relate's load (security backlog item 20).

## `ask` (2B-0c)

`ask <graph.rl> <question> [args]` answers deterministically (no AI) from a graph written by `scan --graph`. It opens the file read-only, never writes it, and prints JSON on stdout.

**Who writes the graph file:** `scan --graph` creates it; `angio map` and `angio stepup` add measured runs to it (temp copy + atomic replace, see "Measurements on the map"); `ask`, `angio aim` and `angio measure` only read it.

| Question | Answers |
|---|---|
| `uses <KIND>` | endpoints whose handler reaches a Datastore or ExternalService of that kind |
| `needs <SETTING>` | endpoints whose handler reaches a method that NEEDS the setting |
| `trace <METHOD> <PATH>` | every method, datastore, external service and setting reachable from that endpoint (path as in facts.json, e.g. `/api/orders/{id}`) |
| `impacted-by <KIND or SETTING>` | `uses` and `needs` together, worded "what breaks if X fails" |
| `runs` | every mapped run, oldest first: id, kind, endpoint, users, avgMs, p95Ms, tracedRequests (see "Measurements on the map") |
| `hotspots <METHOD> <PATH> [--run <id>\|latest]` | where that endpoint's time went in one run (default: the latest by start time) |

- **Paths:** fixed Cypher with bound parameters: `allShortestPaths((e)-[:HANDLED_BY|CALLS*1..26]->(m))`, then the `USES`/`NEEDS` edge. Only endpoints have `HANDLED_BY` and nothing points at them, so this is HANDLED_BY then CALLS*0..25. The engine stops on cycles.
- **One answer per (endpoint, target):** the shortest path, then the one whose weakest certainty is strongest, then node-key order.
- **Each answer has** `endpoint`, `target`, `certainty` (the weakest on the path), `length` (edges) and `path` (every node and edge with its properties, rule and evidence).
- **Answer order:** by endpoint path (null last), method, handler, then target (methods, datastores, services, settings).
- **The output also includes** `graph.complete`, `graph.unresolvedCalls` and `truncated` (more than 1,000 answers or 100,000 path rows). `depthLimitReached` and `depthLimitedEndpoints` list endpoints whose handler reaches a method only through more than 25 calls; the scan computes this with a breadth-first search. Empty answers on an incomplete graph do not mean "nothing breaks".
- **Exit codes:** 0 answered (possibly with no answers), 2 usage error, 3 graph missing, unreadable or not a DevBuddy graph, 1 unexpected failure.
- **Git Bash on Windows** rewrites arguments that start with `/` into Windows paths. Use `MSYS_NO_PATHCONV=1` for `trace` there.

## `angio` (2B-1a): measure one endpoint under load

The "angiogram" sends virtual users to an app running **on this machine** and measures where the
time goes. `angio map` (2B-1b-2) then puts the measurements onto the graph; see "Measurements on the map".

```
powershell -ExecutionPolicy Bypass -File tools\angio\fetch-agent.ps1        # once: download + verify the agent
java -jar runner\target\devbuddy-runner.jar angio aim --graph <g.rl> --endpoint "POST /checkout" [--sample 0.1]
java -jar runner\target\devbuddy-runner.jar angio measure --graph <g.rl> --endpoint "POST /checkout" \
        --base-url http://localhost:8080 --users 50 --duration 60s [--ramp-up 10s] [--body <json> | --body-file <f>]
java -jar runner\target\devbuddy-runner.jar angio stepup --graph <g.rl> --endpoint "POST /checkout" \
        --base-url http://localhost:8080 --levels 10,25,50,100,200 --duration 30s [--warmup 10s] [--ramp-up 5s] \
        [--body <json> | --body-file <f>]
java -jar runner\target\devbuddy-runner.jar angio map --graph <g.rl> --run <run folder>
java -jar runner\target\devbuddy-runner.jar angio verify-agent [<agent.jar>]
```

- **Measuring tool:** the OpenTelemetry Java agent, pinned to **2.33.1**, the last release before
  2.34.0. The URL, size and SHA-256 are in `tools/angio/otel-agent.properties` and in `OtelAgent`,
  and `OtelAgentTest` fails if they drift apart. The hash matches both the GitHub release-asset
  digest and Maven Central's `.sha256`.
  - `fetch-agent.ps1` downloads to a temp file, checks the hash and only then keeps the jar in
    `%LOCALAPPDATA%\DevBuddy\otel\2.33.1\`. A mismatch deletes the download and exits 1. An
    existing jar with the wrong hash is refused, never silently replaced.
  - `verify-agent` accepts only a regular file (not a link) with the pinned size and hash.
  - The jar is never committed (`*javaagent*.jar` is gitignored).
- **`aim`:** collects every `Method` node reachable from the endpoint, using the same
  `HANDLED_BY|CALLS*1..26` shortest paths as `ask`, with the graph opened read-only (`DyeAim`).
  - Methods are grouped by class, and overloads become one name. It prints the
    `otel.instrumentation.methods.include` value (`pkg.Cls[m1,m2];pkg.Other[m3]`) and writes it
    to `include.txt`.
  - It also writes the agent's declarative config, `otel.yaml`. Both files go in
    `%LOCALAPPDATA%\DevBuddy\angio\live\`.
  - Names that aren't plain ASCII Java identifiers refuse the whole aim, and so do more than 2,000
    methods.
  - Plain accessors are left out of the dye: names whose every reachable overload is a
    zero-argument `getX()`/`isX()`. `aim` lists the ones it skipped.
- **Agent config (`otel.yaml`, `-Dotel.config.file`):**
  - Traces are written as OTLP JSON lines to `live\traces.jsonl` by the agent's
    `otlp_file/development` exporter.
  - Metrics and logs are off.
  - The Hibernate instrumentation is off, because its spans repeat every JDBC span.
  - 2% of requests are traced (`parent_based` + `trace_id_ratio_based`), so every trace is kept
    or dropped whole. Tracing everything made the agent drop single spans at a few thousand
    requests per second, which left incomplete traces and too-low DB counts.
  - Batches are exported every 500 ms, with a 200,000-span queue.
  - Why not `logging-otlp`: the agent captures that exporter's java.util.logging output into its
    own log, so it can't be sent to a file of its own.
- **`measure`:**
  1. Checks the loopback rule and the caps, then that the endpoint is in the graph. Paths with
     `{var}` are not supported yet.
  2. Notes the size of `live\traces.jsonl`.
  3. Runs the load.
  4. Waits until the file has stopped growing for 1.5 s (at most 15 s; 3 s if it never grows).
  5. Creates `%LOCALAPPDATA%\DevBuddy\angio\runs\<yyyyMMdd-HHmmss>-<6 hex>\` and copies in only
     the complete lines the run added (`traces.jsonl`) plus `load-summary.json`.
  6. Prints the plain summary on stdout.
- **Virtual users (`LoadGenerator`):** one Java 21 virtual thread per user, each in a closed loop
  (it sends the next request when the previous one is answered). With a ramp-up, users start
  evenly spread over it. Requests use `java.net.http`, time out after 30 s, never follow
  redirects and use no proxy.
  - A request is an error when it gets a non-2xx status, times out or fails with an I/O error.
  - The summary has requests, successes, errors by kind, avg, p50, p95 (nearest rank), max and
    requests per second.
  - **Caps:** 200 users, 5 minutes, ramp-up no longer than the duration, a 64 KB body and
    1,000,000 requests (the run stops early and says so).
- **Loopback only (`LoopbackGuard`, no override):** the host must literally be `localhost`,
  `127.0.0.1` or `[::1]`, and every address it resolves to must be loopback. Only http/https,
  no user info, and the base URL is `scheme://host:port` only.
- **DB calls per request (`TraceFile`):** for each SERVER span of the endpoint that started after
  the run began (method, plus `http.route` or else `url.path`), it counts the CLIENT spans with
  `db.system` or `db.system.name` in the same trace. Only ids, kinds, times and those attribute
  keys are read; SQL text is never kept. Broken lines are counted and skipped.
- **Plain summary:** for example, "Sent 50 virtual users to checkout for 60 seconds. Average
  checkout time: 8.9 ms (slowest 5%: 25 ms). Requests: 336690, about 5610 per second. Errors: 0.
  Each checkout made 53 database calls (counted on 6713 sampled requests)."
  - Times, requests and errors cover every request.
  - The DB count comes from the sampled traces.
  - When clearly fewer traces arrive than the ratio predicts, it says the count may be low.
  - When there are none, it says so instead of guessing.
- **Where things are written:** only below the DevBuddy data folder: `%LOCALAPPDATA%\DevBuddy`,
  `~/Library/Caches/DevBuddy` or `$XDG_CACHE_HOME`/`~/.cache/DevBuddy`. `-Ddevbuddy.data.dir`
  replaces it. A data folder path with spaces or special characters is refused.
  - Never inside a scanned repository.
  - The runner starts no processes: `GitProcess` stays the only launcher.
  - `tools\angio\start-demo.ps1 -Graph <g.rl> [-Endpoint ...] [-ItemsPerCart N] [-Db h2|postgres]`
    does the launching: check that port 8080 (and with `-Db postgres` 55432) is free (else it names
    the busy port and how to find its process, and starts nothing; `toolsngio\ports.ps1`, tested by
    `toolsngio	est-ports.ps1`), build the jars if missing, `verify-agent`, `aim`, then
    `java -javaagent:<jar> -Dotel.config.file=<otel.yaml> -jar quickcart-demo.jar` in the
    foreground.
- **`stepup` (2B-1b-1): find the breaking point.**
  1. Checks everything before any request is sent: the levels (1 to 10 of them, each 1-200 users,
     each higher than the one before), every level against the same loopback rule and caps as
     `measure`, the warm-up, a 30-minute limit on the whole run, and the endpoint in the graph.
  2. Runs a warm-up once at the first level's users (default 10 s, `--warmup 0s` skips it). It is
     not counted; only its request and error counts go into the summary.
  3. Runs a `measure` at each level in order, into
     `%LOCALAPPDATA%\DevBuddy\angio\stepups\<yyyyMMdd-HHmmss>-<6 hex>\users-010\` (and so on),
     each with `load-summary.json` and `traces.jsonl`, as `measure` writes them.
  4. Maps each level onto the graph right after it is measured (as `angio map`, kind
     `stepup-level`). A level that cannot be mapped never stops the step-up: its entry in
     `stepup-summary.json` gets `mapped: false` and a fixed `mapReason`.
  5. Writes `stepup-summary.json` next to the level folders and prints the result.
  - **Breaking point rule** (printed with the reason): the first level where the slowest 5% (p95)
    is more than 2x the first level's p95 and at least 100 ms above it, or where errors are at least
    1% of requests. A smaller rise on a fast page is noted as "Got slower ... but still fast: not a
    breaking point" (from 10 ms up). The rate test uses the same rule with 50 ms (`Slowdown`). Errors on
    the first level count too. A level where no request finished is a breaking point. If no
    level matches: "No breaking point found up to N users."
  - **Early stop:** when a level hits the 1,000,000-request cap, more than 20% of its requests
    fail, or none finish, the later levels are not run, and the output says why and which ones.
  - The DB-call count comes from the level with the most traced requests and says "about" when
    the levels disagree.
  - **Rate limits (2B-2a).** All virtual users come from one machine, so an app with a rate limiter
    answers some of them with HTTP **429**, or **503 with a `Retry-After` header**.
    - These answers are counted as `rateLimited` (by kind `429`/`503`). They are not errors, not
      successes, and not in the times: the average, p95 and error share cover only the requests the
      app answered. A plain 503 (no `Retry-After`), other 5xx, timeouts and I/O errors stay errors.
    - They are **never a breaking point**. A level the limiter answered entirely is skipped by the
      rule and stops the step-up early ("every request was rate-limited (the app's limiter is
      protecting it)"); the p95 baseline is the first level the app answered.
    - The text adds "N rate-limited" per level and a closing line: "The app's rate limiter answered
      some requests from N users on: its protection working, not the app breaking."
    - `load-summary.json` gets `rateLimited` and `rateLimitedByKind`, `stepup-summary.json` gets a
      per-level `rateLimited` and `rateLimitedFromUsers`, and the `Run` node gets `rateLimited`
      (absent on runs mapped before 2B-2a). `ask runs` and `ask hotspots` show it.
    - **DevBuddy never tries to get around a limiter:** no extra headers (no `X-Forwarded-For` or
      similar; only `Content-Type` with a body), no varied source, no retries. Each user keeps its
      closed loop unchanged (`Retry-After` is not used to pace or dodge). `RateLimitTest` checks this.
  - **Shared code.** The step-up itself is `angio.StepUpRun` (the CLI and the chat agent run the
    same code; a listener sees progress and may skip the remaining levels), and one measured run
    is `angio.Measurement`.
  - For example, from the demo on Postgres (2026-11-24, one Windows laptop):
    ```
    Step-up test on checkout (30 seconds per level):
      10 users: avg 159 ms, slowest 5% 271 ms, 0 errors
      25 users: avg 328 ms, slowest 5% 574 ms, 0 errors
      50 users: avg 744 ms, slowest 5% 1.5 s, 0 errors
      100 users: avg 1.1 s, slowest 5% 1.9 s, 0 errors
      200 users: avg 2.3 s, slowest 5% 4.4 s, 0 errors
    Breaking point: about 25 users (slowest 5% went from 271 ms to 574 ms). Each checkout made 53 database calls.
    ```
- **Trace files are large.** At about 5,000 checkouts per second, one 60 s run writes about 400 MB
  (at 2% sampling). The live file keeps growing until it is deleted, and nothing deletes old runs
  yet.
- **Exit codes:** 0 ok (a step-up with a breaking point is still 0), 2 usage (including
  `--levels` that aren't comma-separated whole numbers), 3 graph missing or unreadable, 4 data
  folder (or, for `map`, the graph file) not writable, 5 refused (loopback rule, caps, level rules,
  the 30-minute step-up limit, agent check, unknown endpoint, path variables, a `--run` folder
  outside the data folder), 1 unexpected.

## Measurements on the map (2B-1b-2): `angio map`, `ask runs`, `ask hotspots`

`angio map --graph <g.rl> --run <run folder>` reads a run folder (`load-summary.json` +
`traces.jsonl`), matches every span of the endpoint's sampled requests to a graph node, and stores
the result **beside** the code graph. Existing nodes, edges and their evidence are never changed.
Nothing is deleted except an earlier copy of the same run.

- **Which folders:** a measure run folder directly in `...\angio\runs\`, or a level folder
  (`users-NNN`) of a step-up in `...\angio\stepups\<id>\`. No part of the way may be a link or
  junction (exit 5 otherwise). The **run id is the folder name only** (a step-up level:
  `<stepup folder>-users-050`); no path, user name or host name is ever stored.
- **Span allowlist (`SpanMatcher.read`):** trace/span/parent id, kind, start/end time,
  `http.request.method`/`http.method`, `http.route`/`url.path`/`http.target`, `code.namespace`,
  `code.function`, `code.function.name`, `db.system`/`db.system.name`. Nothing else is read: not
  the span name, `db.statement`, `server.address`, `db.connection_string`, `db.user`,
  `process.command_line` or `host.name`.
- **Matching:**
  - The endpoint's SERVER span (method + route) -> its `Endpoint`.
  - Spans with a db system -> a `Datastore`, through a fixed table (`postgresql`, `h2`, `mysql`,
    `mariadb`, `mongodb`, `redis`). An unknown system is unmatched.
  - Spans with code attributes (dyed methods and the agent's Spring Data spans, old or new
    attribute names) -> the `Method` with that class and name. When several overloads share the
    name, the first by key is used and the match is marked `"by-name"`.
  - Everything else is unmatched, counted by span **kind** only (never by name).
- **Numbers (`RunMetrics`):** per trace, the tree under the endpoint's SERVER span that started in
  the run's window.
  - Total = a span's duration. Self = its duration minus the merged time of its direct children
    (clipped, never below 0).
  - Spans not reachable from the root count as unmatched.
  - Sums per node are divided by the traced requests. `selfShare` = self time / the endpoint's
    server time.
  - Endpoint + nodes + unmatched shares add up to about 100% (exactly, for sequential spans).
- **Stored shape.** The store version stays 1; `ask trace|uses|needs` and `aim` give the same
  answers after a mapping.

| Element | Properties |
|---|---|
| `Run` node | `id`, `kind` (`measure`\|`stepup-level`), `users`, `durationSeconds`, `startedAt`, `sampleRatio`, `tracedRequests`, `requests`, `avgMs`, `p95Ms`, `errors`, `rateLimited` (2B-2a; absent on older runs), `agentVersion`, `unmatchedShare`, `unmatchedByKind` (JSON, kind -> share), `rule` |
| `(Run)-[:RAN_AGAINST]->(Endpoint)` | `selfMsPerRequest`, `selfShare` (the request outside every traced call) |
| `(Run)-[:MEASURED]->(Method)` | `callsPerRequest`, `totalMsPerRequest`, `selfMsPerRequest`, `selfShare`, `spanCount`, `match` (`exact`\|`by-name`) |
| `(Run)-[:OBSERVED_DATASTORE]->(Datastore)` | `callsPerRequest`, `selfMsPerRequest`, `selfShare`. A datastore the run did not hit gets no edge ("possible, not seen in this run") |

  Every new edge has `rule: "angio-measured"` and `evidence`
  `{"rule":"angio-measured","runId":..,"samples":<traced requests>}`.
- **Writing:**
  - The `.rl` file is copied to `.<name>.<random>.tmp.rl` next to it.
  - The run is written in one transaction. It first removes that run id's own Run node and
    edges, so mapping twice never duplicates.
  - The copy then replaces the original atomically. On any failure the temp file is removed and
    the original is untouched.
  - **On Windows the replace fails while another program (for example a running `ask`) has the
    graph open.** `map` then exits 4 with "another program may have it open (close it and try
    again). The graph was not changed".
- **`ask <g> hotspots`** prints JSON on stdout and the plain-English summary on stderr. Every
  number in it is a stored property. Lines are ranked by self time (the real culprit). A method's
  datastores come from its `USES` edges, tagged with whether this run observed them.

Real output (the demo, the 2026-11-24 step-up's 50-user level, graph from a fresh `scan`):

```
Where checkout time goes (50 users, Postgres, based on 38 sampled checkouts):
  1. CheckoutController.checkout: 1 call per checkout, 80% of the time on its own (647 ms per checkout including what it calls)
  2. Postgres (database calls): 53 calls per checkout, 19% of the time
  3. CartItemRepository.findById: 50 calls per checkout, 1% of the time on its own (110 ms per checkout including what it calls) -> H2 (possible, not seen in this run), Postgres (observed)
  ...
Unmatched: 0%.
Database: the map said possibly H2 or POSTGRESQL; this run observed POSTGRESQL.
```

For the controller, "on its own" is the time inside its span but outside the
`CheckoutService.checkout` span. That includes Spring's transaction proxy around the service
(getting a connection, the commit). At 50 users this is probably connection-pool wait, but that
is a hypothesis, not yet measured (see later-list item 13).

## The connection pool (2B-1b-3): measure the wait for a database connection

- **On the graph (`scan`):** a `ConnectionPool:HikariCP` node appears when a dependency brings
  HikariCP (`spring-boot-starter-data-jpa`, `-jdbc`, `-data-jdbc`, or `com.zaxxer:HikariCP`) and the
  app has a relational datastore. It does not appear when `spring.datasource.type` names another
  class.
  - Properties: `kind`, `maxSize`, `maxSizeSource`.
    - `configured`: the default profile's `spring.datasource.hikari.maximum-pool-size`, with its
      file and line as evidence.
    - `default`: HikariCP's own 10. The evidence is the dependency line with rule
      `hikaricp-library-default`; the value is a library default, not read from the repo.
    - `unresolved`: the setting exists but is not a literal number. No `maxSize` is stored.
  - Other profiles' values go into `maxSizeByProfile`.
  - `(ConnectionPool)-[:POOLS]->(Datastore)` edges follow the USES rule: CERTAIN for one relational
    datastore, else POSSIBLE.
  - Only the kebab-case key is read (no relaxed binding, no env vars).
- **The dye (`aim`):** when the graph has that node, `aim` adds
  `com.zaxxer.hikari.HikariDataSource[getConnection]` to the method include list.
  - This is the `DataSource` entry point Hibernate calls. Its span covers the queue wait for a free
    connection (and creating one if the pool must grow).
  - The agent's own `jdbc-datasource` instrumentation is off by default in 2.33.1, so nothing else
    traces it.
  - `HikariPool.getConnection(long)` is internal and would double the spans.
- **Measured:** `SpanMatcher` maps those spans to the pool node. Runs store
  `(Run)-[:MEASURED_POOL {callsPerRequest, totalMsPerRequest, selfMsPerRequest, selfShare, spanCount}]->(ConnectionPool)`
  and `Run.poolSize` / `poolSizeSource`.
- **`ask hotspots`** shows the pool as a line of its own, for example: "Waiting for a database
  connection (pool of 10, default): 80% of the time (1 wait per checkout, 333 ms per checkout)".
  - When the start script overrode the size: "(pool of 50 in this run, set at start; the code's
    config: 10, default)".
  - When the run's size is not known: "...; size in this run not recorded".
  - Graphs and runs from before 2B-1b-3 have no pool line.
- **Sample ratio:** `aim --sample <ratio>` (0.001-1.0, default 0.02) writes it into `otel.yaml`
  and `live\agent-settings.json`.
  - `measure`/`stepup` read the ratio back. They prefer `live\app-start.json` (what the running
    app was started with), then `agent-settings.json`, and otherwise "assumed default". They warn
    when the two files disagree.
  - The summary says the ratio ("counted on 329 sampled requests, 10% of requests traced").
- **`start-demo.ps1 -PoolSize N -Sample R`:**
  - `-PoolSize` (1-200; at most 90 with `-Db postgres`) is passed only as the app argument
    `--spring.datasource.hikari.maximum-pool-size=N` for that start. No file is edited, and `scan`
    never sees it.
  - `-Sample` goes to `aim --sample`.
  - Just before launch the script writes `live\app-start.json`
    (`{db, sampleRatio, poolSizeOverride, poolEnvOverride}`) and deletes it when the app exits.
    `poolEnvOverride` is true when a `SPRING_DATASOURCE_HIKARI_*` or `SPRING_APPLICATION_JSON`
    variable could also set the size; the run then says "unknown".
- **Manual checks for the script** (there are no PowerShell tests; checked 2026-11-25). Each of
  these exits 1 before any build or Docker step, with a message:
  - `-PoolSize 300`, `-PoolSize -1`;
  - `-PoolSize 95 -Db postgres`;
  - `-Sample 2`, `-Sample abc`, `-Sample 0.0001`.

  After a run, `live\app-start.json` is gone and `docker ps -a` no longer lists
  `devbuddy-quickcart-pg`.

**The experiment** (Postgres demo, `stepup --levels 10,25,50,100 --duration 30s`, `-Sample 0.1`,
2026-11-25, one Windows laptop):

| 50 users | A: pool 10 (default) | B: `-PoolSize 50` |
|---|---|---|
| average / slowest 5% | 420 ms / 499 ms | 213 ms / 257 ms |
| waiting for a connection | **80%** (333 ms per checkout) | **0%** (<0.1 ms) |
| Postgres (53 calls) | 18% (77 ms) | 95% (202 ms) |
| controller's own time | 0.7% (2.8 ms) | 3% (6.9 ms) |
| breaking point | about 25 users | about 50 users |

The pool wait is the time that 2B-1b-2 could only show as the controller's "own time".
A bigger pool removed the wait, but each checkout's database time went up 2.6x: the queue partly
moved into Postgres. At 100 users with pool 50 the wait is back at 49%. A bigger pool confirms
the cause but is not the fix. The fix is to hold a connection for fewer round trips (the N+1).

### Demo, end to end (Windows, PowerShell)

```
runner\mvnw.cmd -f runner\pom.xml -DskipTests package
powershell -ExecutionPolicy Bypass -File tools\angio\fetch-agent.ps1
mkdir $env:LOCALAPPDATA\DevBuddy\graphs -Force
java -jar runner\target\devbuddy-runner.jar scan demo\quickcart-demo --graph $env:LOCALAPPDATA\DevBuddy\graphs\quickcart-demo.rl
powershell -ExecutionPolicy Bypass -File tools\angio\start-demo.ps1 -Graph $env:LOCALAPPDATA\DevBuddy\graphs\quickcart-demo.rl
#   add -Db postgres for a real database (Docker Desktop must be running; see below),
#   -Sample 0.1 to trace 10% of requests, -PoolSize 50 to try another pool size for this start only
# second window, once "Started QuickcartDemoApplication" shows:
Set-Content -Encoding ascii $env:LOCALAPPDATA\DevBuddy\body.json '{"cartId":1}'
java -jar runner\target\devbuddy-runner.jar angio measure --graph $env:LOCALAPPDATA\DevBuddy\graphs\quickcart-demo.rl `
    --endpoint "POST /checkout" --base-url http://localhost:8080 --users 50 --duration 60s `
    --body-file $env:LOCALAPPDATA\DevBuddy\body.json
# or find the breaking point (about 4 minutes):
java -jar runner\target\devbuddy-runner.jar angio stepup --graph $env:LOCALAPPDATA\DevBuddy\graphs\quickcart-demo.rl `
    --endpoint "POST /checkout" --base-url http://localhost:8080 --levels 10,25,50,100,200 --duration 30s `
    --body-file $env:LOCALAPPDATA\DevBuddy\body.json
# put a measure run on the map (the folder measure printed; stepup maps its levels itself):
java -jar runner\target\devbuddy-runner.jar angio map --graph $env:LOCALAPPDATA\DevBuddy\graphs\quickcart-demo.rl `
    --run $env:LOCALAPPDATA\DevBuddy\angio\runs\<run folder>
java -jar runner\target\devbuddy-runner.jar ask $env:LOCALAPPDATA\DevBuddy\graphs\quickcart-demo.rl runs
java -jar runner\target\devbuddy-runner.jar ask $env:LOCALAPPDATA\DevBuddy\graphs\quickcart-demo.rl hotspots POST /checkout
```

`body.json` lives in the DevBuddy data folder, not in the repository.

Use `--body-file` from PowerShell 5.1: it strips the double quotes from a JSON `--body`
argument. Run a short warm-up first, because the first seconds after start include JIT warm-up
(`stepup` does this itself).

**`-Db postgres`.** In-memory H2 has no network cost, so the N+1 stays cheap on H2. With
`-Db postgres` every one of a checkout's 53 database calls goes to a separate server.
- The script checks Docker first. If it isn't running, it stops with "Docker is not running.
  Start Docker Desktop and run this again."
- It refuses to start when a container named `devbuddy-quickcart-pg` already exists, and prints
  the command to remove it (`docker rm -f devbuddy-quickcart-pg`). It never removes it for you.
- It starts `postgres:18.7-alpine3.24` pinned by digest, with `--rm`, the port on
  `127.0.0.1:55432` only, and no host volumes.
- It makes a new random password for every start. The password reaches docker and the app only
  through environment variables. It is never printed or written to a file.
- It waits for `pg_isready`, polled once a second for at most 60 s. This happens before the app
  starts, so it adds nothing to the measurement.
- It runs the app with `--spring.profiles.active=postgres`.
- Ctrl+C or the app exiting stops the container, and `--rm` deletes it with its data.
- Manual checks (there are no PowerShell tests): Docker stopped (or `DOCKER_HOST` pointed at a
  missing pipe) gives the message above and exit 1; a leftover container is refused; after
  stopping the app, `docker ps -a` no longer lists `devbuddy-quickcart-pg`.

**H2 vs Postgres** (`stepup --levels 10,25,50,100,200 --duration 30s`, 2026-11-24, one Windows
laptop): on H2 the average stays between 55 and 90 ms at every level and there is no breaking
point up to 200 users. On Postgres the average goes from 159 ms to 2.3 s and the breaking point is
about 25 users. The traces confirm which database each run used: every DB span has `db.system`
`h2` or `postgresql`, respectively.

## facts.json (schemaVersion 4)

The file is deterministic: fixed key order, 2-space indent, LF line endings, UTF-8, no timestamps, no absolute paths. The same tree gives byte-identical output.

```json
{
  "schemaVersion": 4,
  "repo": { "commitSha": "40-hex | null", "dirty": false, "fileSource": "git | walk" },
  "scan": { "filesSeen": 11, "dirsSkipped": ["node_modules", "target"], "limitsHit": [] },
  "stacks": [
    {
      "id": "java-maven@.",
      "kind": "java-maven",
      "path": ".",
      "role": "backend | frontend | tooling | auxiliary",
      "parent": "stack id | null",
      "members": ["api", "common"],
      "evidence": {
        "rule": "maven",
        "confirmed": true,
        "confirmReason": "marker pom.xml",
        "matched": [ { "path": "pom.xml", "sha256": "hex | null", "size": 310 } ]
      }
    }
  ],
  "testTarget": { "stackId": "java-maven@. | null", "status": "KNOWN | UNRESOLVED", "reason": "SINGLE_BACKEND" },
  "facts": [
    {
      "name": "java.version", "value": "21 | null",
      "status": "KNOWN | DEFAULTED | UNRESOLVED | CONFLICT", "label": "VERIFIED",
      "module": "api", "profile": "null | default | prod",
      "evidence": [ { "rule": "maven-property", "path": "api/pom.xml", "line": 11, "commitSha": "hex | null", "sha256": "hex" } ],
      "overridden": [ { "value": "17", "evidence": [] } ],
      "candidates": [],
      "reason": "null | text"
    },
    { "name": "env.DB_PASSWORD", "required": true, "default": null, "evidence": [], "reason": "null | text" }
  ],
  "endpoints": [
    {
      "method": "GET | POST | PUT | DELETE | PATCH | HEAD | OPTIONS | TRACE | ANY",
      "path": "/shop/api/orders/{id} | null",
      "pathVariables": ["id"],
      "handler": "com.quickcart.api.OrderController.getOrder",
      "module": "api",
      "status": "KNOWN | UNRESOLVED",
      "reason": "null | text",
      "rawPath": "null | expression text (only when path is null)",
      "evidence": [ { "rule": "handler-mapping", "path": "api/src/main/java/com/quickcart/api/OrderController.java", "line": 13, "commitSha": "hex | null", "sha256": "hex" } ]
    }
  ],
  "endpointsComplete": false,
  "graph": { "nodes": 21, "edges": 16, "unresolvedCalls": 6, "complete": true, "file": "graph.rl | null" },
  "warnings": [
    { "code": "SECRET_FILE_PRESENT", "path": ".env", "message": "..." },
    { "code": "LITERAL_SECRET", "key": "admin.password", "path": "api/src/main/resources/application.yml", "line": 11, "message": "..." }
  ]
}
```

- **Ordering:**
  - Stack `id` is `kind@path`, where `.` is the repository root.
  - Stacks are sorted root first, then by path.
  - `matched` includes the marker files of all members and is sorted by path.
  - Warnings are sorted by code, then path, then line, then key.
  - Facts are sorted by module, name, profile, value; `env.*` facts (which have no module) come first.
  - Endpoints are sorted by path (null last), method, handler.
  - Evidence is sorted by path, line, rule. `overridden` is in precedence order. `overridden` and `candidates` are always arrays.
- **`sha256`** is computed over the working-tree bytes exactly as read from disk. Line-ending
  settings such as `core.autocrlf` change those bytes, so the same commit can give different
  evidence hashes on different machines. Compare hashes only between scans made on the same
  checkout. The runner's own fixtures are marked `-text` in `.gitattributes`, so they keep the
  same bytes on every OS.
- **Facts:** `reason` is required unless the status is KNOWN. `candidates` is non-empty only for CONFLICT, and then `value` is null. `envVar` appears only when set. In warnings, `key` and `line` appear only when set.

**Warning codes:**
- git: `GIT_UNAVAILABLE`, `NOT_A_GIT_REPO`, `UNCOMMITTED_CHANGES`
- paths: `PATH_OUTSIDE_ROOT`, `SYMLINK_SKIPPED`, `SUBMODULE_SKIPPED`, `SPECIAL_FILE_SKIPPED`, `PATH_UNREADABLE`
- limits: `DEPTH_LIMIT_HIT`, `FILE_LIMIT_HIT`, `FILE_TOO_LARGE`
- detection and secrets: `MARKER_UNPARSEABLE`, `DOCKERFILE_ONLY`, `SECRET_FILE_PRESENT`
- config facts: `PARENT_OUTSIDE_REPO`, `PARENT_NOT_FOUND`, `CONFIG_UNPARSEABLE`, `LITERAL_SECRET`
- source facts: `SOURCE_UNPARSEABLE`, `SOURCE_LIMIT_HIT`, `ENDPOINTS_NOT_COVERED`, `DUPLICATE_ENDPOINT`, `ENV_NAME_COMPUTED`
- code graph: `GRAPH_LIMIT_HIT`, `GRAPH_NOT_COVERED`, `GRAPH_DATASTORE_UNKNOWN` (a source that fails to parse gives the same `SOURCE_UNPARSEABLE` as the endpoint passes, reported once)

**`graph`** (schemaVersion 4): `nodes` and `edges` count the code graph (without the GraphInfo node), `unresolvedCalls` the calls with no edge, `complete` as described in "Code graph", and `file` the base name of the `--graph` file (never a path), or null. The graph is always built; only `file` depends on `--graph`.

## Tests

**Known issues:** `LoadGeneratorTest.connectionFailuresAreIoErrors` is flaky (timing-sensitive after
`server.stop(0)`); it failed once on 2026-11-27 and passed when re-run. Not fixed yet.

`runner/mvnw test`. Fixtures live in `src/test/resources/fixtures/`. Names that the repository's `.gitignore` hides are stored as `__node_modules` and `__target` and renamed when a fixture is loaded. No `.env` is committed: tests write one containing a random canary and check that it never appears in output. Likewise `quickcart-config` (in `application.yml`), `quickcart-endpoints` (in the deliberately broken `Broken.java`) and `quickcart-graph` (in `PaymentService.java`) commit only the placeholder `__CANARY__`, which the tests replace with a random value before scanning. The `quickcart-graph` canary test runs the runner as a separate process and checks the graph file's bytes, its properties, facts.json, stdout and stderr. `graph-cases` covers an interface with two implementations, overloads, a `var` receiver and a call cycle. The real-symlink tests are skipped (and reported as skipped) on Windows machines that can't create symlinks. Junction tests cover the same code paths there.

## Tests that sometimes fail on timing

Two tests send real load to a stub that answers almost at once, so a short delay on the machine can look like a
breaking point:

- runner: `RateStepUpTest.stopsWhenTheTargetRateWasMeasured`
- agent: `ConfigChatTest.theModelRunsTheRateTestAfterTheYes`

Checked on 2026-12-23, one Windows laptop. Both failed in the first full run (both suites at the same time) and in the
first rerun. After that, one at a time: at 193d1a7 (before the request timer change in a134e81) they passed 6 of 6 and
3 of 3; at d0ae140 plus a page-only change they passed 12 of 12 and 6 of 6. The failures did not come back on either
side, so the cause is not proven and nothing points to a134e81. Run the runner and agent suites one after the other.
If one of these fails, run it again alone.
