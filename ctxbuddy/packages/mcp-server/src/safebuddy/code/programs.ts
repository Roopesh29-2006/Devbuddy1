/** Other programs that SafeBuddy runs: Git, and Gitleaks and OSV-Scanner when they are on this computer. */
import { spawn } from "node:child_process";
import fs from "node:fs";
import path from "node:path";

const TIMEOUT_MS = 180_000;

/**
 * The program's full path, from the folder in SAFEBUDDY_TOOLS or from PATH. Always a full path: Windows
 * also looks in the current folder, and a project could have a program with this name.
 */
export function findProgram(name: "git" | "gitleaks" | "osv-scanner"): string | null {
  const wanted = process.platform === "win32" ? new RegExp(`^${name}(?:_windows_amd64)?\\.exe$`, "i") : new RegExp(`^${name}(?:_(?:linux|darwin)_\\w+)?$`);
  for (const dir of [process.env.SAFEBUDDY_TOOLS, ...(process.env.PATH ?? "").split(path.delimiter)]) {
    if (!dir || !path.isAbsolute(dir)) continue;
    try {
      const file = fs.readdirSync(dir).find((f) => wanted.test(f));
      if (file) return path.join(dir, file);
    } catch {
      // a folder in PATH that does not exist
    }
  }
  return null;
}

/** Runs a program to its end. Null when it did not finish in time or could not start. */
export function runProgram(file: string, args: string[], cwd: string): Promise<{ code: number; out: string } | null> {
  return new Promise((resolve) => {
    const child = spawn(file, args, { cwd, stdio: ["ignore", "pipe", "ignore"], windowsHide: true, timeout: TIMEOUT_MS });
    const chunks: Buffer[] = [];
    child.stdout.on("data", (c: Buffer) => chunks.push(c));
    child.on("error", () => resolve(null));
    child.on("close", (code) => resolve(code === null ? null : { code, out: Buffer.concat(chunks).toString("utf-8") }));
  });
}
