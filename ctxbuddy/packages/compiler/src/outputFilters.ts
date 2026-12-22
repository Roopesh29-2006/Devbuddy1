/**
 * Filters: rules for the output of one kind of command, as data. People can add their own in a file;
 * the ones below cover tools that need no code of their own.
 */
import { capLines, collapseBlank, ERROR_RE, plainLines } from "./outputLines.js";

export interface OutputFilter {
  name: string;
  /** Tested on every command of a script, without environment settings and `2>&1`. */
  command: RegExp;
  except?: RegExp;
  /** Never touch the output of this command. */
  raw?: boolean;
  /** When a line matches `pattern` and none matches `unless`, show this text instead of everything. */
  instead?: Array<{ pattern: RegExp; show: string; unless?: RegExp }>;
  /** Lines to leave out. */
  drop?: RegExp[];
  /** Only these lines stay, and lines that report an error. */
  keep?: RegExp[];
  /** Lines that go when nothing is left under them. */
  headings?: RegExp[];
  replace?: Array<{ pattern: RegExp; with: string }>;
  /** Longer lines are cut. */
  maxLine?: number;
  /** The number of lines to show from the start and the end. Error lines in between stay. */
  head?: number;
  tail?: number;
  /** Shown when nothing is left. */
  empty?: string;
  /** Also for longer scripts that run this command: the patterns match nobody else's lines. */
  anywhere?: boolean;
  /** Nothing of value is dropped, so do not say where the full output is. */
  quiet?: boolean;
  /** Run the command through `ctx-compile run`, so that a failing run is shortened as well. */
  wrap?: boolean;
  tests?: FilterTest[];
}

export interface FilterTest {
  input: string;
  expect: string;
}

export const matchesCommand = (filter: OutputFilter, command: string): boolean =>
  filter.command.test(command) && !filter.except?.test(command);

/** Patterns see this much of a line, so that a careless one cannot take forever on a huge line. */
const TESTED_CHARS = 2000;

const some = (patterns: RegExp[] | undefined, line: string) => {
  const start = line.slice(0, TESTED_CHARS);
  return patterns?.some((re) => re.test(start)) ?? false;
};

/**
 * Lines after a filter. With `partly`, other commands printed some of them, so only the rules that
 * name single lines apply and every other line stays exact.
 */
export function filterLines(filter: OutputFilter, printed: string[], partly = false): string[] {
  if (!partly && filter.instead) {
    const seen = (re: RegExp) => printed.some((l) => some([re], plainLines(l)[0]));
    const whole = filter.instead.find((r) => seen(r.pattern) && !(r.unless && seen(r.unless)));
    if (whole) return [whole.show];
  }
  let lines: string[] = [];
  for (const line of printed) {
    let text = plainLines(line)[0];
    if (some(filter.drop, text)) continue;
    if (!partly && filter.keep && !some(filter.keep, text) && !ERROR_RE.test(text)) continue;
    const plain = text;
    for (const r of filter.replace ?? []) text = text.slice(0, TESTED_CHARS).replace(r.pattern, r.with) + text.slice(TESTED_CHARS);
    if (text === "" && plain !== "") continue;
    if (filter.maxLine && text.length > filter.maxLine) text = `${text.slice(0, filter.maxLine)}...`;
    lines.push(partly && text === plain ? line : text);
  }
  if (filter.headings) {
    const isHeading = lines.map((l) => some(filter.headings, plainLines(l)[0]));
    lines = lines.filter((_, i) => {
      if (!isHeading[i]) return true;
      let next = i + 1;
      while (lines[next]?.trim() === "") next++;
      return next < lines.length && !isHeading[next];
    });
  }
  if (partly) return lines;
  lines = collapseBlank(lines.map((l) => l.trimEnd()));
  if (lines[0] === "") lines.shift();
  if (lines.at(-1) === "") lines.pop();
  if (filter.head !== undefined || filter.tail !== undefined) {
    lines = capLines(lines, filter.head ?? 0, filter.tail ?? 0, 0);
  }
  return lines.length > 0 ? lines : [filter.empty ?? "(no other output)"];
}

/** The filter's own examples that do not give the expected text. */
export function failedTests(filter: OutputFilter): Array<FilterTest & { got: string }> {
  return (filter.tests ?? []).flatMap((t) => {
    const got = filterLines(filter, plainLines(t.input.trimEnd())).join("\n").trim();
    return got === t.expect.trim() ? [] : [{ ...t, got }];
  });
}

const text = (...lines: string[]) => lines.join("\n");

export const BUILT_IN_FILTERS: readonly OutputFilter[] = [
  {
    name: "terraform",
    command: /^(?:terraform|tofu|terragrunt)(?: -\S+)* (?:apply|destroy|init|import|refresh)\b/,
    drop: [
      /^\S+: (?:Still )?(?:[Cc]reating|[Mm]odifying|[Dd]estroying|[Rr]eading|[Rr]efreshing state)\.\.\./,
      /^\S+: Read complete after /,
      /^- (?:Finding|Installing|Reusing previous version of|Using previously-installed) /,
      /^(?:Initializing (?:the backend|provider plugins|modules)|Acquiring state lock|Releasing state lock)/,
      /^Terraform (?:has created a lock file|has been successfully initialized)|^OpenTofu (?:has created a lock file|has been successfully initialized)/,
      /^(?:selections it made above\.|so that (?:Terraform|OpenTofu) can guarantee|you run "(?:terraform|tofu) init")/,
      /^You may now begin working with |^any changes that are required for your |^should now work\.$/,
      /^If you ever set or change modules |^rerun this command to reinitialize |^commands will detect it and remind you /,
    ],
    anywhere: true,
    empty: "(ready)",
    tests: [
      {
        input: text(
          "aws_vpc.main: Refreshing state... [id=vpc-1]",
          "aws_instance.web: Creating...",
          "aws_instance.web: Still creating... [10s elapsed]",
          "aws_instance.web: Creation complete after 12s [id=i-0a1b]",
          "",
          "Apply complete! Resources: 1 added, 0 changed, 0 destroyed."
        ),
        expect: text("aws_instance.web: Creation complete after 12s [id=i-0a1b]", "", "Apply complete! Resources: 1 added, 0 changed, 0 destroyed."),
      },
    ],
  },
  {
    name: "pulumi",
    command: /^pulumi (?:up|update|preview|destroy|refresh)\b/,
    drop: [/^@ (?:previewing|updating|destroying|refreshing)/, / (?:creating|updating|deleting|reading|refreshing|replacing) \(\d+s\)\s*$/],
    anywhere: true,
    tests: [
      {
        input: text(
          "@ updating.....",
          " +  aws:s3:Bucket logs creating (0s) ",
          " +  aws:s3:Bucket logs created (2s) ",
          "Resources:",
          "    + 1 created"
        ),
        expect: text("+  aws:s3:Bucket logs created (2s)", "Resources:", "    + 1 created"),
      },
    ],
  },
  {
    name: "ansible",
    command: /^ansible-playbook\b/,
    except: / (?:-v+|--verbose|--list-\w+|--syntax-check)\b/,
    drop: [/^(?:ok|skipping|included): \[?[^\]]*\]?(?: => \(item=.*\))?\s*$/],
    headings: [/^(?:TASK|RUNNING HANDLER|PLAY) \[/],
    replace: [{ pattern: / \*{3,}$/, with: "" }],
    tests: [
      {
        input: text(
          "PLAY [web] *********************************************************",
          "",
          "TASK [Gathering Facts] *********************************************",
          "ok: [web1]",
          "ok: [web2]",
          "",
          "TASK [Copy config] *************************************************",
          "changed: [web1]",
          "ok: [web2]",
          "",
          "TASK [Restart] *****************************************************",
          'fatal: [web2]: FAILED! => {"msg": "no such service"}',
          "",
          "PLAY RECAP *********************************************************",
          "web1                       : ok=3    changed=1    unreachable=0    failed=0"
        ),
        expect: text(
          "TASK [Copy config]",
          "changed: [web1]",
          "",
          "TASK [Restart]",
          'fatal: [web2]: FAILED! => {"msg": "no such service"}',
          "",
          "PLAY RECAP",
          "web1                       : ok=3    changed=1    unreachable=0    failed=0"
        ),
      },
    ],
  },
  {
    name: "docker",
    command: /^(?:docker|podman)(?:-compose| compose)?(?: -\S+(?: \S+\.ya?ml)?)* (?:up|down|start|stop|restart|rm|create|pull|push|run)\b/,
    drop: [
      /^\s*[0-9a-f]{12}:? (?:Pulling fs layer|Waiting|Downloading|Verifying Checksum|Download complete|Extracting|Pull complete|Already exists|Preparing|Pushing|Pushed|Layer already exists|Mounted from)\b/,
      /^\s*(?:Container|Network|Volume|Image) \S+\s+(?:Creating|Starting|Stopping|Removing|Recreate|Restarting|Waiting|Pulling|Building)\s*$/,
      /^\s*\S+ Pulling\s*$/,
      /^\[\+\] (?:Running|Building|Pulling|up|down) /,
    ],
    anywhere: true,
    quiet: true,
    tests: [
      {
        input: text(
          "16: Pulling from library/postgres",
          "a1b2c3d4e5f6: Pulling fs layer",
          "a1b2c3d4e5f6: Verifying Checksum",
          "a1b2c3d4e5f6: Pull complete",
          "Digest: sha256:0011",
          "Status: Downloaded newer image for postgres:16",
          " Container shop-db-1  Creating",
          " Container shop-db-1  Created",
          " Container shop-db-1  Starting",
          " Container shop-db-1  Started"
        ),
        expect: text(
          "16: Pulling from library/postgres",
          "Digest: sha256:0011",
          "Status: Downloaded newer image for postgres:16",
          " Container shop-db-1  Created",
          " Container shop-db-1  Started"
        ),
      },
    ],
  },
  {
    name: "apt",
    command: /^(?:sudo )?apt(?:-get)?(?: -\S+)* (?:install|update|upgrade|dist-upgrade|full-upgrade|remove|purge|autoremove)\b/,
    drop: [
      /^(?:Get|Hit|Ign):\d+ /,
      /^(?:Reading package lists|Building dependency tree|Reading state information|Calculating upgrade)/,
      /^(?:Selecting previously unselected package |Preparing to unpack |Unpacking |Setting up |Processing triggers for |\(Reading database )/,
      /^(?:Extracting templates from packages|Preconfiguring packages|debconf: )/,
      /^WARNING: apt does not have a stable CLI interface/,
    ],
    tests: [
      {
        input: text(
          "Reading package lists...",
          "The following NEW packages will be installed:",
          "  jq libjq1",
          "Get:1 http://deb.debian.org/debian bookworm/main amd64 jq amd64 1.6 [64.9 kB]",
          "Unpacking jq (1.6-2.1) ...",
          "Setting up jq (1.6-2.1) ...",
          "E: Unable to locate package nothere"
        ),
        expect: text("The following NEW packages will be installed:", "  jq libjq1", "E: Unable to locate package nothere"),
      },
    ],
  },
  {
    name: "brew",
    command: /^brew (?:install|upgrade|reinstall|update|bundle)\b/,
    drop: [
      /^==> (?:Downloading|Fetching|Pouring|Auto-updat|Running `brew cleanup|Installing dependencies for|Installing \S+ dependency)/,
      /^(?:Already downloaded: |Adjust how often this is run with|Hide these hints with|Disable this behaviour by setting|Removing: )/,
      /^#+\s*[\d.]+%$/,
    ],
    tests: [
      {
        input: text(
          "==> Downloading https://ghcr.io/v2/homebrew/core/jq/manifests/1.7",
          "######################################################################## 100.0%",
          "==> Pouring jq--1.7.arm64_sonoma.bottle.tar.gz",
          "==> Caveats",
          "Read the manual.",
          "🍺  /opt/homebrew/Cellar/jq/1.7: 20 files, 1.3MB"
        ),
        expect: text("==> Caveats", "Read the manual.", "🍺  /opt/homebrew/Cellar/jq/1.7: 20 files, 1.3MB"),
      },
    ],
  },
  {
    name: "packages",
    command:
      /^(?:composer (?:install|update|require)|bundle(?: install| update)?|gem install|poetry (?:install|add|update|lock)|bun (?:install|add|i)|go (?:mod (?:tidy|download)|get|install)|cargo (?:fetch|update|install|add)|conda (?:install|create|env)|flutter pub get|dart pub get|dotnet (?:restore|add package)|nuget restore|mix deps\.get|pod install)\b/,
    drop: [
      /^\s*-? ?(?:Downloading|Extracting|Fetching|Using|Resolving|Updating dependencies|Loading composer|Locking|Collecting|Preparing|Determining projects|Writing \S+ to disk) /,
      /Extracting archive$/,
      /^go: (?:downloading|finding) /,
      /^\s*(?:Compiling|Downloaded|Checking|Fresh|Updating \S+ index|Blocking waiting for file lock)\b/,
      /looking for funding|`composer fund`|^\s*\d+\/\d+ \[[=>-]+\]/,
    ],
    tests: [
      {
        input: text("go: downloading github.com/a/b v1.2.0", "go: downloading github.com/a/c v0.3.0", "go: added github.com/a/b v1.2.0"),
        expect: "go: added github.com/a/b v1.2.0",
      },
      {
        input: text("Using rake 13.0.6", "Fetching rack 3.0.8", "Installing rack 3.0.8", "Bundle complete! 3 Gemfile dependencies, 9 gems now installed."),
        expect: text("Installing rack 3.0.8", "Bundle complete! 3 Gemfile dependencies, 9 gems now installed."),
      },
    ],
  },
  {
    name: "make",
    command: /^(?:g?make|cmake|ninja|meson compile|pio run|platformio run)\b/,
    drop: [
      /^g?make(?:\[\d+\])?: (?:Entering|Leaving) directory /,
      /^g?make(?:\[\d+\])?: (?:Nothing to be done for |'[^']+' is up to date)/,
      /^\[\s*\d+%\] (?:Building|Generating|Built target|Automatic|Copying)\b/,
      /^\[\d+\/\d+\] (?:Building|Compiling|Generating|Linking|Creating|Performing)\b/,
      /^(?:Scanning dependencies of target|Consolidate compiler generated dependencies)/,
      /^-- (?:Detecting|Check for working|Performing Test|Looking for) /,
      /^(?:Compiling|Archiving|Indexing) \.pio\//,
      // Quiet rules of the Linux kernel, Buildroot and Automake.
      /^ {2}(?:CC|CXX|LD|AR|AS|CPP|CCLD|CXXLD|HOSTCC|HOSTLD|GEN|UPD|CHK|CALL|INSTALL|STRIP|XZ|GZIP|OBJCOPY|MODPOST|DTC|SYNC|DESCEND|WRAP|YACC|LEX)(?: \[M\])? +\S+$/,
    ],
    anywhere: true,
    quiet: true,
    tests: [
      {
        input: text(
          "make[1]: Entering directory '/app/lib'",
          "[ 50%] Building C object CMakeFiles/a.dir/a.c.o",
          "a.c:3:5: warning: unused variable 'x'",
          "[100%] Built target a",
          "make[1]: Leaving directory '/app/lib'"
        ),
        expect: "a.c:3:5: warning: unused variable 'x'",
      },
    ],
  },
  {
    name: "rsync",
    command: /^rsync\b/,
    drop: [/^\s*[\d,.]+[KMG]?\s+\d+%\s+[\d.]+[kMG]?B\/s\s/, /^(?:sending|receiving) incremental file list$/],
    anywhere: true,
    quiet: true,
    tests: [
      {
        input: text("sending incremental file list", "src/a.ts", "          1,234 100%    1.18MB/s    0:00:00 (xfr#1, to-chk=0/3)", "total size is 1,234  speedup is 1.00"),
        expect: text("src/a.ts", "total size is 1,234  speedup is 1.00"),
      },
    ],
  },
  {
    name: "download",
    command: /^(?:curl|wget)\b/,
    drop: [
      /^\s*% Total\s+% Received % Xferd\b|^\s+Dload\s+Upload\s+Total\s+Spent\b/,
      /^\s*\d+\s+[\d.]+[kMG]?\s+\d+\s+[\d.]+[kMG]?\s+\d+\s+[\d.]+[kMG]?\s+[\d.]+[kMG]?\s+[\d.]+[kMG]?\s+[\d:-]+\s+[\d:-]+\s+[\d:-]+\s+[\d.]+[kMG]?$/,
      /^\s*\d+[KMG]?(?: [.,]{2,10})+\s+\d+% /,
    ],
    anywhere: true,
    quiet: true,
    tests: [
      {
        input: text(
          "  % Total    % Received % Xferd  Average Speed   Time    Time     Time  Current",
          "                                 Dload  Upload   Total   Spent    Left  Speed",
          "\r  0     0    0     0    0     0      0      0 --:--:-- --:--:-- --:--:--     0\r100    15  100    15    0     0   5432      0 --:--:-- --:--:-- --:--:--  5437",
          '{"status":"ok"}'
        ),
        expect: '{"status":"ok"}',
      },
    ],
  },
  {
    name: "ping",
    command: /^ping\b/,
    drop: [/^(?:\d+ bytes from |Reply from \S+ bytes=)/],
    tests: [
      {
        input: text(
          "PING db (10.0.0.2) 56(84) bytes of data.",
          "64 bytes from db (10.0.0.2): icmp_seq=1 ttl=64 time=0.05 ms",
          "Request timed out.",
          "2 packets transmitted, 1 received, 50% packet loss, time 1001ms"
        ),
        expect: text("PING db (10.0.0.2) 56(84) bytes of data.", "Request timed out.", "2 packets transmitted, 1 received, 50% packet loss, time 1001ms"),
      },
    ],
  },
  {
    name: "ps",
    command: /^ps\b/,
    drop: [/\s\[[^\]\s]+\]$/],
    maxLine: 200,
    tests: [
      {
        input: text("USER  PID COMMAND", "root    2 [kthreadd]", "me    812 node server.js"),
        expect: text("USER  PID COMMAND", "me    812 node server.js"),
      },
    ],
  },
  {
    name: "kubectl",
    command: /^(?:kubectl|oc) (?:apply|rollout|wait|delete|create|scale)\b/,
    except: / (?:-o|--output|history)\b/,
    drop: [/^\S+ unchanged(?: \(.*\))?$/, /^Waiting for (?:deployment|daemon set|statefulset|\d+ pods|partitioned roll out|rollout) .*\.\.\.$/i],
    empty: "(nothing changed)",
    tests: [
      {
        input: text(
          "service/shop unchanged",
          "deployment.apps/shop configured",
          'Waiting for deployment "shop" rollout to finish: 1 of 3 updated replicas are available...',
          'deployment "shop" successfully rolled out'
        ),
        expect: text("deployment.apps/shop configured", 'deployment "shop" successfully rolled out'),
      },
    ],
  },
  {
    name: "xcodebuild",
    command: /^xcodebuild\b/,
    except: / (?:-list|-showBuildSettings|-version|-showsdks)\b/,
    keep: [/\b(?:warning|note): /, /^\*\* .+ \*\*$/, /^\s*Executed \d+ tests?/, /^Test (?:Suite|Case) .* failed/, /^Testing failed:/],
    drop: [/^Test (?:Suite|Case) .* passed/],
    tests: [
      {
        input: text(
          "CompileSwift normal arm64 /app/A.swift (in target 'Shop' from project 'Shop')",
          "    cd /app",
          "/app/A.swift:3:9: error: cannot find 'x' in scope",
          "Test Case '-[ShopTests testAdd]' passed (0.001 seconds).",
          "** BUILD FAILED **"
        ),
        expect: text("/app/A.swift:3:9: error: cannot find 'x' in scope", "** BUILD FAILED **"),
      },
    ],
  },
  {
    name: "swift",
    command: /^swift (?:build|test|run|package)\b/,
    drop: [
      /^\[\d+\/\d+\] (?:Compiling|Emitting|Linking|Build|Write|Planning|Merging|Wrapping)\b/,
      /^(?:Building for \w+\.\.\.|Fetching |Fetched |Computing version for |Computed |Creating working copy |Working copy of )/,
      /^Test Case '.*' (?:started\.|passed \()/,
    ],
    tests: [
      {
        input: text("Building for debugging...", "[3/7] Compiling Shop Cart.swift", "/app/Cart.swift:9:5: error: missing return", "Build complete! (3.1s)"),
        expect: text("/app/Cart.swift:9:5: error: missing return", "Build complete! (3.1s)"),
      },
    ],
  },
];
