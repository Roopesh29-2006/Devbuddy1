import fs from "node:fs";
import path from "node:path";
import { parse, parseDocument } from "yaml";
import { cliCommand, normalizePage } from "./devbuddy.js";

/** The parts of devbuddy.yml that CTXbuddy uses. DevBuddy itself checks the whole file. */
export interface AppConfig {
  file: string;
  local: boolean;
  /** Absolute. */
  appDir: string;
  port: number;
  baseUrl: string;
  command?: string;
  build?: string;
  jar?: string;
  javaArgs: string;
  appArgs: string;
  passEnv: string[];
  healthPath: string;
  logLine?: string;
  readyTimeoutSeconds: number;
  testCommand?: string;
  targetP95Ms?: number;
  /** Request body file per page, absolute. */
  bodies: Record<string, string>;
}

type Section = Record<string, unknown>;

const section = (v: unknown): Section =>
  typeof v === "object" && v !== null && !Array.isArray(v) ? (v as Section) : {};
const str = (v: unknown): string | undefined =>
  (typeof v === "string" || typeof v === "number") && String(v).trim() ? String(v).trim() : undefined;

export function readAppConfig(file: string): AppConfig {
  let root: Section;
  try {
    root = section(parse(fs.readFileSync(file, "utf-8")));
  } catch (e) {
    const missing = (e as NodeJS.ErrnoException).code === "ENOENT";
    throw new Error(
      missing
        ? `${file} does not exist. Create it with \`${cliCommand("setup <project folder>")}\`.`
        : `${file} could not be read: ${(e as Error).message.split("\n")[0]}`
    );
  }
  const dir = path.dirname(path.resolve(file));
  const [target, start, ready, load] = ["target", "start", "ready", "load"].map((k) => section(root[k]));
  const port = Number(target.port ?? 8080);
  const bodies: Record<string, string> = {};
  for (const [page, body] of Object.entries(section(section(root.pages).bodies))) {
    if (typeof body === "string") bodies[normalizePage(page)] = path.resolve(dir, body);
  }
  return {
    file: path.resolve(file),
    local: (str(target.mode) ?? "local") === "local",
    appDir: path.resolve(dir, str(target.appDir) ?? "."),
    port,
    baseUrl: `http://localhost:${port}`,
    command: str(start.command),
    build: str(start.build),
    jar: str(start.jar),
    javaArgs: str(start.javaArgs) ?? "",
    appArgs: str(start.appArgs) ?? "",
    passEnv: Array.isArray(start.passEnv) ? start.passEnv.map(String) : [],
    healthPath: str(ready.healthUrl) ?? "/",
    logLine: str(ready.logLine),
    readyTimeoutSeconds: Number(ready.timeoutSeconds ?? 180),
    testCommand: str(section(root.test).command),
    targetP95Ms: load.targetP95Ms === undefined ? undefined : Number(load.targetP95Ms),
    bodies,
  };
}

/**
 * The config a diagnosis runs with, for a copy in .perf/configs: paths made absolute, because
 * DevBuddy reads them relative to the file, and `start.command` run through `ctx-compile start-app`,
 * because DevBuddy starts it without a shell and `npm start` needs one on Windows.
 */
export function configForRun(file: string, cliPath: string, users?: number): string {
  const cfg = readAppConfig(file);
  const doc = parseDocument(fs.readFileSync(file, "utf-8"));
  if (cfg.local) doc.setIn(["target", "appDir"], cfg.appDir);
  if (cfg.local && cfg.command) doc.setIn(["start", "command"], appCommand(cliPath, "start-app", cfg.file));
  if (users !== undefined) doc.setIn(["load", "targetUsers"], users);
  const bodies = section(section(doc.toJS()).pages).bodies;
  for (const page of Object.keys(section(bodies))) {
    const body = cfg.bodies[normalizePage(page)];
    if (body) doc.setIn(["pages", "bodies", page], body);
  }
  return doc.toString();
}

/** The command line DevBuddy runs in a copy; it splits words itself and keeps double quotes together. */
export function appCommand(cliPath: string, verb: "start-app" | "test-app", configFile: string, dir?: string): string {
  const q = (p: string) => `"${p.replace(/\\/g, "/")}"`;
  return `node ${q(cliPath)} ${verb} --config ${q(configFile)}${dir ? ` --dir ${q(dir)}` : ""}`;
}
