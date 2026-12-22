import path from "node:path";
import { classifyCommand, matchesCommand, printedCommands, type OutputFilter } from "@ctx-compile/compiler/output";
import { ownFilters } from "./filters.js";

/**
 * True for a plain test, build, lint or type-check command: no operators, no quoting,
 * no watch mode. `run` accepts nothing else, so allowing it does not allow other commands,
 * except those the user named with `wrap: true` in their own filter file.
 */
export function isWrappable(command: string, own: readonly OutputFilter[] = []): boolean {
  const cmd = command.trim().replace(/\s+2>&1$/, "");
  if (!/^[\w@%+=:,./\\ -]+$/.test(cmd)) return false;
  const plain = printedCommands(cmd).commands[0]?.text ?? "";
  const mine = own.filter((f) => matchesCommand(f, plain));
  if (mine.some((f) => f.raw)) return false;
  if (mine.some((f) => f.wrap)) return true;
  if (/(?:^|\s)(?:-w|--watch\S*|watch|--ui|(?:--)?serve\S*|dev|start)(?:\s|$)/.test(cmd)) return false;
  if (/^(?:docker|terraform)\b/.test(cmd)) return false; // shortened after the run, never run by us
  const kind = classifyCommand(cmd);
  // `gh pr checks` only reads, and it ends with an error whenever a check has failed.
  return kind === "test" || kind === "build" || (kind === "github" && plain.startsWith("gh pr checks"));
}

function shellFor(): string | true {
  // On Windows prefer Git Bash when the caller runs in it, so "./mvnw" works as typed.
  const shell = process.env.SHELL;
  return shell && /bash(?:\.exe)?$/i.test(shell) && path.isAbsolute(shell) ? shell : true;
}

/**
 * Runs the command, prints its shortened output, and returns its own exit code.
 * `tail` is the number of lines the caller will keep, so savings are measured against those.
 */
export async function runCommand(command: string, tail?: number): Promise<number> {
  if (!isWrappable(command, await ownFilters(process.cwd()).catch(() => []))) {
    console.error(
      `ctx-compile run: only plain test, build, lint and type-check commands are accepted, and those with "wrap: true" in your own filters; got: ${command}`
    );
    return 2;
  }
  const { spawn } = await import("node:child_process");
  const shrink = import("./shrink.js"); // loads while the command runs
  const chunks: Buffer[] = [];
  const code = await new Promise<number>((resolve) => {
    const child = spawn(command, {
      shell: shellFor(),
      stdio: ["ignore", "pipe", "pipe"],
      windowsHide: true,
    });
    child.stdout.on("data", (d: Buffer) => chunks.push(d));
    child.stderr.on("data", (d: Buffer) => chunks.push(d));
    child.on("error", (err) => {
      chunks.push(Buffer.from(`${err.message}\n`));
      resolve(127);
    });
    child.on("close", (c) => resolve(c ?? 1));
  });
  const raw = Buffer.concat(chunks).toString("utf-8");
  const short = await (await shrink).shrinkOutput(command, raw, process.cwd(), tail).catch(() => null);
  process.stdout.write(`${(short ?? raw).trimEnd()}\n`);
  return code;
}
