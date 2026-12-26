import { execFile } from "node:child_process";
import { promisify } from "node:util";

const execFileAsync = promisify(execFile);

export interface CoChangePair {
  fileA: string;
  fileB: string;
  weight: number;
}

/** One commit of the project: its message and the files it changed. */
export interface PastCommit {
  message: string;
  files: string[];
}

/** The project's recent commits, newest first, or none when it is not a git repo. */
export async function readPastCommits(repoRoot: string, maxCommits = 400): Promise<PastCommit[]> {
  try {
    const { stdout } = await execFileAsync(
      "git",
      ["-c", "core.quotepath=off", "log", `--max-count=${maxCommits}`, "--no-merges", "--relative", "--name-only", "--pretty=format:%x01%s%x02"],
      { cwd: repoRoot, maxBuffer: 20 * 1024 * 1024 }
    );
    return stdout.split("\x01").slice(1).map((block) => {
      const [message, names = ""] = block.split("\x02");
      return { message, files: names.split(/\r?\n/).filter(Boolean) };
    });
  } catch {
    return [];
  }
}

/**
 * Mines recent git commits to find files that frequently change together.
 * Gracefully returns an empty list if the directory is not a git repo.
 */
export async function mineGitCoChanges(
  repoRoot: string,
  maxCommits = 150
): Promise<CoChangePair[]> {
  try {
    const { stdout } = await execFileAsync(
      "git",
      [
        "log",
        `--max-count=${maxCommits}`,
        "--name-only",
        "--pretty=format:---COMMIT---",
      ],
      { cwd: repoRoot, maxBuffer: 5 * 1024 * 1024 }
    );

    const commits = stdout
      .split("---COMMIT---")
      .map((block) =>
        block
          .split(/\r?\n/)
          .map((line) => line.trim().replace(/\\/g, "/"))
          .filter(Boolean)
      )
      .filter((files) => files.length >= 2 && files.length <= 20);

    const pairCounts = new Map<string, number>();

    for (const files of commits) {
      const unique = Array.from(new Set(files)).sort();
      const commitWeight = 1 / Math.sqrt(unique.length);
      for (let i = 0; i < unique.length; i++) {
        for (let j = i + 1; j < unique.length; j++) {
          const key = `${unique[i]}|||${unique[j]}`;
          pairCounts.set(key, (pairCounts.get(key) ?? 0) + commitWeight);
        }
      }
    }

    const pairs: CoChangePair[] = [];
    for (const [key, rawWeight] of pairCounts.entries()) {
      if (rawWeight < 0.7) continue;
      const [fileA, fileB] = key.split("|||");
      pairs.push({
        fileA,
        fileB,
        weight: Math.min(1.0, rawWeight / 5),
      });
    }

    return pairs;
  } catch {
    return [];
  }
}
