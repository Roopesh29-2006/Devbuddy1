import fs from "node:fs";
import path from "node:path";
import { IGNORE_DIRS, type ContextCompiler, type PageInfo } from "@ctx-compile/compiler";
import { stringify } from "yaml";

export type Stack = "node" | "python" | "maven" | "gradle";

export interface Project {
  stack: Stack;
  /** The app's folder inside the repo, with "/" ("" = the repo itself). */
  dir: string;
  start: { command?: string; build?: string; jar?: string };
  port: number;
  healthPath: string;
  testCommand?: string;
  pages: PageInfo[];
  /** Things the person should check, one sentence each. */
  notes: string[];
}

const MANIFESTS: Array<[string, Stack]> = [
  ["package.json", "node"],
  ["pom.xml", "maven"],
  ["build.gradle", "gradle"],
  ["build.gradle.kts", "gradle"],
  ["pyproject.toml", "python"],
  ["requirements.txt", "python"],
  ["manage.py", "python"],
];

function read(...parts: string[]): string {
  try {
    return fs.readFileSync(path.join(...parts), "utf-8");
  } catch {
    return "";
  }
}

function stackOf(dir: string): Stack | null {
  return MANIFESTS.find(([f]) => fs.existsSync(path.join(dir, f)))?.[1] ?? null;
}

/** Source files under `dir`. Only code files are opened, never .env or other settings. */
function sources(dir: string, ext: RegExp, limit = 1500): string[] {
  const out: string[] = [];
  const queue = [dir];
  while (queue.length > 0 && out.length < limit) {
    const at = queue.shift() as string;
    for (const e of fs.readdirSync(at, { withFileTypes: true })) {
      if (e.name.startsWith(".") || IGNORE_DIRS.has(e.name) || /^(?:tests?|__tests__)$/.test(e.name)) continue;
      const full = path.join(at, e.name);
      if (e.isDirectory()) queue.push(full);
      else if (ext.test(e.name) && !/\.(?:test|spec|d)\.\w+$/.test(e.name)) out.push(full);
    }
  }
  return out;
}

function firstMatch(files: string[], patterns: RegExp[]): string | undefined {
  const texts = files.map((f) => read(f));
  for (const re of patterns) {
    for (const t of texts) {
      const m = re.exec(t);
      if (m) return m[1];
    }
  }
  return undefined;
}

const HEALTH = /\/(?:healthz?|health-?check|ping|status|ready|readyz|live|livez|up)$/i;

function healthPage(pages: PageInfo[], notes: string[]): string {
  const gets = pages.filter((p) => p.method === "GET" && !/[:{<]/.test(p.path));
  const page = gets.find((p) => HEALTH.test(p.path)) ?? gets.find((p) => p.path === "/") ?? gets[0];
  if (!page) {
    notes.push('No page was found in the code. Set ready.healthUrl to one that answers "200 OK", and list the pages to test.');
    return "/";
  }
  if (!HEALTH.test(page.path)) notes.push(`No health page was found, so ${page.path} is used to see that the app is up.`);
  return page.path;
}

function nodeProject(dir: string, notes: string[]): Pick<Project, "start" | "port" | "testCommand"> {
  let pkg: { scripts?: Record<string, string>; main?: string; dependencies?: Record<string, string> } = {};
  try {
    pkg = JSON.parse(read(dir, "package.json"));
  } catch {
    notes.push("package.json is not valid JSON.");
  }
  const scripts = pkg.scripts ?? {};
  const script = scripts.start ?? "";
  const watches = /nodemon|--watch|ts-node-dev|tsx watch/.test(script);
  const entry = [pkg.main, "server.js", "app.js", "index.js", "src/server.js", "src/app.js", "src/index.js"].find(
    (f) => f && /\.[cm]?js$/.test(f) && fs.existsSync(path.join(dir, f))
  );
  let command: string;
  if (/^node [\w./-]+$/.test(script)) command = script;
  else if (script && !watches) command = "npm start";
  else if (entry) command = `node ${entry}`;
  else {
    command = "npm start";
    notes.push('No start script was found. Set start.command to the command that starts the app, like "node server.js".');
  }
  if (scripts.build && /\b(?:dist|build|out)\/|next start/.test(script)) command = `npm run build && ${command}`;
  const port = firstMatch(sources(dir, /\.[cm]?[jt]s$/), [
    /\bPORT\b\s*(?:\|\||\?\?)\s*["'`]?(\d{2,5})/,
    /\.listen\(\s*(?:\{\s*port:\s*)?(\d{2,5})/,
    /\bport\s*[:=]\s*(\d{2,5})/i,
  ]);
  if (!port) notes.push("The port was not found in the code, so 3000 is used.");
  const test = scripts.test && !/no test specified/.test(scripts.test) ? "npm test" : undefined;
  return { start: { command }, port: Number(port ?? 3000), testCommand: test };
}

function pythonProject(dir: string, notes: string[]): Pick<Project, "start" | "port" | "testCommand"> {
  const files = sources(dir, /\.py$/);
  const port = firstMatch(files, [/\bport\s*=\s*(\d{2,5})/, /["']PORT["']\s*,\s*["']?(\d{2,5})/]);
  const app = (kind: string) => {
    for (const f of files) {
      const name = new RegExp(`^(\\w+)\\s*(?::[^=\\n]+)?=\\s*(?:\\w+\\.)?${kind}\\(`, "m").exec(read(f))?.[1];
      if (name) return { name, module: path.relative(dir, f).replace(/\.py$/, "").split(path.sep).join(".") };
    }
    return null;
  };
  const tests = fs.existsSync(path.join(dir, "tests")) || /pytest/.test(read(dir, "requirements.txt") + read(dir, "pyproject.toml"));
  const testCommand = tests ? "python -m pytest -q" : undefined;
  const fast = app("FastAPI");
  if (fast) {
    const p = Number(port ?? 8000);
    return { start: { command: `python -m uvicorn ${fast.module}:${fast.name} --port ${p}` }, port: p, testCommand };
  }
  if (fs.existsSync(path.join(dir, "manage.py"))) {
    return {
      start: { command: "python manage.py runserver --noreload 8000" },
      port: 8000,
      testCommand: testCommand ?? "python manage.py test",
    };
  }
  const flask = app("Flask");
  const p = Number(port ?? 5000);
  if (flask) {
    return { start: { command: `python -m flask --app ${flask.module}:${flask.name} run --port ${p}` }, port: p, testCommand };
  }
  notes.push("No FastAPI, Flask or Django app was found. Set start.command and target.port.");
  return { start: { command: "python main.py" }, port: Number(port ?? 8000), testCommand };
}

function javaProject(dir: string, stack: "maven" | "gradle"): Pick<Project, "start" | "port" | "testCommand"> {
  const win = process.platform === "win32";
  const wrapper = stack === "maven" ? (win ? "mvnw.cmd" : "mvnw") : win ? "gradlew.bat" : "gradlew";
  const tool = fs.existsSync(path.join(dir, wrapper)) ? (win ? wrapper : `./${wrapper}`) : stack === "maven" ? "mvn" : "gradle";
  const settings = ["properties", "yml", "yaml"].map((e) => read(dir, `src/main/resources/application.${e}`)).join("\n");
  const port =
    /^\s*server\.port\s*=\s*(?:\$\{\w+:)?(\d+)/m.exec(settings)?.[1] ?? /^server:\s*\n(?:\s+.*\n)*?\s+port:\s*(?:\$\{\w+:)?(\d+)/m.exec(settings)?.[1];
  return stack === "maven"
    ? { start: { build: `${tool} -q -B -DskipTests package`, jar: "target/*.jar" }, port: Number(port ?? 8080), testCommand: `${tool} -q -B test` }
    : { start: { build: `${tool} -q bootJar -x test`, jar: "build/libs/*.jar" }, port: Number(port ?? 8080), testCommand: `${tool} test` };
}

/** Finds the web app in a repo: the folder with a manifest that most pages belong to. Null when there is none. */
export async function detectProject(repoPath: string, compiler: ContextCompiler): Promise<Project | null> {
  const root = path.resolve(repoPath);
  const all = await compiler.listPages(root);
  const byDir = new Map<string, PageInfo[]>();
  for (const p of all) {
    let dir = path.posix.dirname(p.filePath);
    while (dir !== "." && !stackOf(path.join(root, dir))) dir = path.posix.dirname(dir);
    byDir.set(dir, [...(byDir.get(dir) ?? []), p]);
  }
  const best = Array.from(byDir).sort((a, b) => b[1].length - a[1].length)[0];
  const dir = !best || best[0] === "." ? "" : best[0];
  const appDir = path.join(root, dir);
  const stack = stackOf(appDir) ?? (all.some((p) => p.filePath.endsWith(".py")) ? "python" : null);
  if (!stack) return null;
  const web =
    all.length > 0 ||
    fs.existsSync(path.join(appDir, "manage.py")) ||
    /"(?:start|serve)"\s*:/.test(stack === "node" ? read(appDir, "package.json") : "") ||
    /spring-boot/.test(read(appDir, "pom.xml") + read(appDir, "build.gradle") + read(appDir, "build.gradle.kts"));
  if (!web) return null;

  const notes: string[] = [];
  const pages = best?.[1] ?? [];
  const parts =
    stack === "node" ? nodeProject(appDir, notes) : stack === "python" ? pythonProject(appDir, notes) : javaProject(appDir, stack);
  const actuator = /spring-boot-starter-actuator/.test(
    read(appDir, "pom.xml") + read(appDir, "build.gradle") + read(appDir, "build.gradle.kts")
  );
  const healthPath = actuator ? "/actuator/health" : healthPage(pages, notes);
  if (!parts.testCommand) notes.push("No tests were found, so prove_fix can only compare speed and answers.");
  return { stack, dir, healthPath, pages, notes, ...parts };
}

/** `/orders/:id` and `<int:id>` as DevBuddy writes them: `/orders/{id}`. */
const devbuddyPath = (p: string) => p.replace(/:(\w+)/g, "{$1}").replace(/<(?:\w*\{)?(\w+)\}?>/g, "{$1}");

/** devbuddy.yml for a detected project. */
export function configText(p: Project): string {
  const pages = p.pages
    .filter((x) => x.method === "GET" && x.path !== p.healthPath)
    .map((x) => `GET ${devbuddyPath(x.path)}`);
  const writes = p.pages.filter((x) => x.method !== "GET").map((x) => `${x.method} ${devbuddyPath(x.path)}`);
  const part = (name: string, value: unknown, ...comments: string[]) =>
    [...comments.map((c) => `# ${c}`), stringify({ [name]: value }, { lineWidth: 0 }).trimEnd()].join("\n");
  return (
    [
      [
        "# devbuddy.yml: how to start, test and load this app. Written by `ctx-compile setup`; change what is wrong.",
        "# No passwords or keys go in this file: list the NAMES of the variables the app needs in start.passEnv.",
        ...p.notes.map((n) => `# Check: ${n}`),
      ].join("\n"),
      part("target", { mode: "local", appDir: p.dir || ".", port: p.port }),
      part("start", p.start),
      part("ready", { healthUrl: p.healthPath }, "The app is up when this page answers."),
      ...(p.testCommand ? [part("test", { command: p.testCommand }, "Run by prove_fix on a copy of the code.")] : []),
      part(
        "load",
        { targetUsers: 100, secondsBetweenClicks: 1, secondsPerLevel: 5, targetP95Ms: 300 },
        "100 users who click once a second = 100 requests per second. Goal: 95% of answers within targetP95Ms."
      ),
      part(
        "pages",
        { include: pages },
        ...(pages.some((x) => x.includes("{")) ? ["Ids such as {id} are read from the app's other pages; or set samples: {id: '7'}."] : []),
        ...(writes.length > 0
          ? [`Not tested because they change data: ${writes.slice(0, 8).join(", ")}. Add them to allowWrite with a body file in bodies.`]
          : [])
      ),
    ].join("\n\n") + "\n"
  );
}
