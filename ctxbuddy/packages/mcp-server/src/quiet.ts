import { execFileSync, spawnSync } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

/** Above this share of the processor used by other programs, the tested app itself gets slower. */
const BUSY = 0.5;

/** Share of the processor in use over the next `ms` milliseconds, 0 to 1. */
export async function cpuUse(ms: number): Promise<number> {
  const read = () => {
    let idle = 0;
    let all = 0;
    for (const { times } of os.cpus()) {
      idle += times.idle;
      all += times.user + times.nice + times.sys + times.idle + times.irq;
    }
    return { idle, all };
  };
  const a = read();
  await new Promise((r) => setTimeout(r, ms));
  const b = read();
  return b.all > a.all ? 1 - (b.idle - a.idle) / (b.all - a.all) : 0;
}

/** Names of the programs that use the processor most, or "" when they can't be read. */
function busiest(): string {
  try {
    const run = (file: string, args: string[]) =>
      execFileSync(file, args, { encoding: "utf-8", windowsHide: true, timeout: 15_000, stdio: ["ignore", "pipe", "ignore"] });
    const lines =
      process.platform === "win32"
        ? run("powershell.exe", [
            "-NoProfile",
            "-Command",
            "$a=@{}; Get-Process | % { $a[$_.Id]=$_.CPU }; Start-Sleep -Milliseconds 700; Get-Process | ? { $_.Id -ne $PID -and $a.ContainsKey($_.Id) } | Group-Object ProcessName | % { $g=$_; [pscustomobject]@{ n=$g.Name; c=($g.Group | % { $_.CPU - $a[$_.Id] } | Measure-Object -Sum).Sum } } | Sort-Object c -Descending | Select-Object -First 3 | % n",
          ])
        : run("ps", ["-Ao", "pcpu=,comm="])
            .split("\n")
            .map((l) => /^\s*([\d.]+)\s+(.*)$/.exec(l))
            .sort((a, b) => Number(b?.[1] ?? 0) - Number(a?.[1] ?? 0))
            .map((m) => m?.[2] ?? "")
            .join("\n");
    const names = lines.split(/\r?\n/).map((l) => path.basename(l.trim())).filter(Boolean);
    return Array.from(new Set(names)).slice(0, 3).join(", ");
  } catch {
    return "";
  }
}

export interface QuietOptions {
  maxWaitMs?: number;
  use?: (ms: number) => Promise<number>;
  names?: () => string;
}

/**
 * Waits until other programs leave the processor mostly free, so a load test measures the app and
 * not them. Returns a warning for the result when that did not happen in time.
 */
export async function waitForQuiet(
  say: (line: string) => void,
  { maxWaitMs = 60_000, use = cpuUse, names = busiest }: QuietOptions = {}
): Promise<string | null> {
  const until = Date.now() + maxWaitMs;
  let busy = await use(1500);
  if (busy <= BUSY) return null;
  const who = names();
  const by = who ? ` (most by ${who})` : "";
  say(`Other programs use ${Math.round(busy * 100)}% of the processor${by}; waiting up to ${Math.round(maxWaitMs / 1000)} s for a quieter moment.`);
  while (Date.now() < until) {
    busy = await use(3000);
    if (busy <= BUSY) return null;
  }
  return `other programs used ${Math.round(busy * 100)}% of the processor when the test began${by}, so the times can be too high; close them and run it again for exact numbers`;
}

let real: string | undefined;

/**
 * The `java` on a Windows PATH is often a small launcher that starts the real java.exe as a second
 * process. The real one is needed to raise its priority.
 */
export function realJava(command: string): string {
  if (process.platform !== "win32" || command !== "java") return command;
  if (real === undefined) {
    const { stderr } = spawnSync(command, ["-XshowSettings:properties", "-version"], { encoding: "utf-8", windowsHide: true });
    const home = /^\s*java\.home = (.+?)\s*$/m.exec(stderr ?? "")?.[1];
    const exe = home ? path.join(home, "bin", "java.exe") : "";
    real = fs.existsSync(exe) ? exe : command;
  }
  return real;
}

/**
 * Lets the load generator go first, so requests leave on time on a busy computer. The app it tests
 * keeps the normal priority: Windows does not pass a raised one on. Elsewhere this needs
 * administrator rights and is skipped.
 */
export function raisePriority(pid: number | undefined): void {
  if (pid === undefined || process.platform !== "win32") return;
  try {
    os.setPriority(pid, os.constants.priority.PRIORITY_ABOVE_NORMAL);
  } catch {
    // the test still runs, only less protected from other programs
  }
}
