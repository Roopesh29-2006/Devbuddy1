import { execFile } from "node:child_process";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import { promisify } from "node:util";

const execFileAsync = promisify(execFile);

const SAFE_SEGMENT = /^[a-zA-Z0-9._-]+$/;
const FULL_HTTPS_GITHUB_REGEX =
  /^https:\/\/github\.com\/([a-zA-Z0-9._-]+)\/([a-zA-Z0-9._-]+?)(?:\.git)?\/?$/;
const SHORTHAND_GITHUB_REGEX =
  /^([a-zA-Z0-9._-]+)\/([a-zA-Z0-9._-]+?)(?:\.git)?$/;

export class GitHubRepoValidationError extends Error {
  constructor(message: string) {
    super(message);
    this.name = "GitHubRepoValidationError";
  }
}

export interface ParsedGitHubRepo {
  owner: string;
  repo: string;
  canonicalUrl: string;
}

export interface ClonedGitHubRepo {
  repoUrl: string;
  owner: string;
  repo: string;
  localPath: string;
  cached: boolean;
  cloneTimeMs: number;
}

function validateSegment(segment: string, label: "owner" | "repo"): void {
  if (!segment || !SAFE_SEGMENT.test(segment)) {
    throw new GitHubRepoValidationError(
      `Invalid GitHub ${label} "${segment}". Only alphanumeric, '.', '_', and '-' characters are allowed.`
    );
  }
  if (segment.startsWith("-")) {
    throw new GitHubRepoValidationError(
      `Invalid GitHub ${label} "${segment}": cannot start with "-".`
    );
  }
  if (segment === "." || segment === ".." || segment.includes("..")) {
    throw new GitHubRepoValidationError(
      `Invalid GitHub ${label} "${segment}": path traversal sequences are not allowed.`
    );
  }
}

export function parseGitHubRepoUrl(input: string): ParsedGitHubRepo {
  const trimmed = (input ?? "").trim();
  if (!trimmed) {
    throw new GitHubRepoValidationError(
      "Repository URL is required (e.g. https://github.com/owner/repo or owner/repo)."
    );
  }

  if (/[\s\0;&|$`<>\\]/.test(trimmed)) {
    throw new GitHubRepoValidationError(
      "Invalid GitHub repository URL: contains disallowed characters."
    );
  }

  let match = FULL_HTTPS_GITHUB_REGEX.exec(trimmed);
  if (!match) {
    // Reject non-GitHub URLs, SSH URLs, or protocol schemes explicitly
    if (
      trimmed.includes("://") ||
      trimmed.startsWith("git@") ||
      trimmed.includes(":")
    ) {
      throw new GitHubRepoValidationError(
        "Only public https://github.com/<owner>/<repo> URLs or <owner>/<repo> shorthands are supported."
      );
    }
    match = SHORTHAND_GITHUB_REGEX.exec(trimmed);
  }

  if (!match) {
    throw new GitHubRepoValidationError(
      "Expected https://github.com/<owner>/<repo> or <owner>/<repo>."
    );
  }

  const owner = match[1];
  const repo = match[2];
  validateSegment(owner, "owner");
  validateSegment(repo, "repo");

  return {
    owner,
    repo,
    canonicalUrl: `https://github.com/${owner}/${repo}`,
  };
}

export async function loadGitHubRepo(
  repoUrl: string,
  refresh = false
): Promise<ClonedGitHubRepo> {
  const { owner, repo, canonicalUrl } = parseGitHubRepoUrl(repoUrl);
  const baseDir = path.resolve(path.join(os.tmpdir(), "ctx-compile-repos"));
  const targetDir = path.resolve(path.join(baseDir, `${owner}__${repo}`));

  if (!targetDir.startsWith(`${baseDir}${path.sep}`)) {
    throw new GitHubRepoValidationError(
      "Resolved target directory escaped cache root."
    );
  }

  let exists = false;
  try {
    const stat = await fs.stat(targetDir);
    exists = stat.isDirectory();
  } catch {
    exists = false;
  }

  if (exists && !refresh) {
    return {
      repoUrl: canonicalUrl,
      owner,
      repo,
      localPath: targetDir,
      cached: true,
      cloneTimeMs: 0,
    };
  }

  await fs.mkdir(baseDir, { recursive: true });
  if (exists) {
    await fs.rm(targetDir, { recursive: true, force: true });
  }

  const start = performance.now();
  try {
    try {
      await runGitClone(canonicalUrl, targetDir);
    } catch (firstErr) {
      const msg =
        firstErr instanceof Error ? firstErr.message : String(firstErr);
      if (/schannel|SEC_E_|CRYPT_E_/i.test(msg)) {
        await fs
          .rm(targetDir, { recursive: true, force: true })
          .catch(() => undefined);
        // Retry with Git's OpenSSL CA bundle (keeps full TLS verification enabled)
        await runGitClone(canonicalUrl, targetDir, [
          "-c",
          "http.sslBackend=openssl",
        ]);
      } else {
        throw firstErr;
      }
    }
  } catch (err) {
    await fs.rm(targetDir, { recursive: true, force: true }).catch(() => undefined);
    const detail =
      err instanceof Error ? err.message : "Unknown git clone error";
    throw new Error(
      `Failed to clone ${canonicalUrl}. Ensure it is a public GitHub repository and git is installed. (${detail})`
    );
  }

  const cloneTimeMs = Math.max(1, Math.round(performance.now() - start));
  return {
    repoUrl: canonicalUrl,
    owner,
    repo,
    localPath: targetDir,
    cached: false,
    cloneTimeMs,
  };
}

async function runGitClone(
  canonicalUrl: string,
  targetDir: string,
  extraGitArgs: string[] = []
): Promise<void> {
  await execFileAsync(
    "git",
    [...extraGitArgs, "clone", "--depth", "1", "--single-branch", canonicalUrl, targetDir],
    {
      timeout: 60_000,
      env: {
        ...process.env,
        GIT_TERMINAL_PROMPT: "0",
      },
    }
  );
}
