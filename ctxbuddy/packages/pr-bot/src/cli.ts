#!/usr/bin/env node
import fs from "node:fs/promises";
import path from "node:path";
import {
  analyzePullRequest,
  postOrUpdateGitHubComment,
} from "./analyzePr.js";

interface CliArgs {
  repo: string;
  base?: string;
  head?: string;
  changed?: string[];
  title?: string;
  budget?: number;
  postGithub: boolean;
  out?: string;
  json: boolean;
  help: boolean;
}

function parseCliArgs(argv: string[]): CliArgs {
  const args: CliArgs = {
    repo: process.cwd(),
    postGithub: false,
    json: false,
    help: false,
  };

  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if ((arg === "--repo" || arg === "-r") && argv[i + 1]) {
      args.repo = argv[++i];
    } else if (arg === "--base" && argv[i + 1]) {
      args.base = argv[++i];
    } else if (arg === "--head" && argv[i + 1]) {
      args.head = argv[++i];
    } else if (arg === "--changed" && argv[i + 1]) {
      args.changed = argv[++i]
        .split(",")
        .map((s) => s.trim())
        .filter(Boolean);
    } else if ((arg === "--title" || arg === "-t") && argv[i + 1]) {
      args.title = argv[++i];
    } else if ((arg === "--budget" || arg === "-b") && argv[i + 1]) {
      const parsed = Number(argv[++i]);
      if (Number.isFinite(parsed) && parsed > 0) {
        args.budget = parsed;
      }
    } else if (arg === "--post-github") {
      args.postGithub = true;
    } else if ((arg === "--out" || arg === "-o") && argv[i + 1]) {
      args.out = argv[++i];
    } else if (arg === "--json") {
      args.json = true;
    } else if (arg === "--help" || arg === "-h") {
      args.help = true;
    }
  }

  return args;
}

async function resolvePrNumberFromEnv(): Promise<{
  prNumber: number | null;
  eventPrTitle?: string;
}> {
  if (process.env.PR_NUMBER) {
    const num = Number(process.env.PR_NUMBER);
    if (Number.isInteger(num) && num > 0) {
      return { prNumber: num };
    }
  }

  const eventPath = process.env.GITHUB_EVENT_PATH;
  if (eventPath) {
    try {
      const raw = await fs.readFile(eventPath, "utf-8");
      const event = JSON.parse(raw) as {
        number?: number;
        pull_request?: { number?: number; title?: string };
      };
      const num = event.pull_request?.number ?? event.number ?? null;
      return {
        prNumber: typeof num === "number" && num > 0 ? num : null,
        eventPrTitle: event.pull_request?.title,
      };
    } catch {
      return { prNumber: null };
    }
  }

  return { prNumber: null };
}

async function main(): Promise<void> {
  const args = parseCliArgs(process.argv.slice(2));

  if (args.help) {
    console.log(
      [
        "Usage: ctx-pr-bot [options]",
        "",
        "Analyzes PR blast radius using Tree-sitter AST + Personalized PageRank.",
        "",
        "Options:",
        "  --repo <path>          Repository root (default: cwd)",
        "  --base <ref>           Git base ref (e.g. origin/main)",
        "  --head <ref>           Git head ref (default: HEAD)",
        "  --changed <a,b,c>      Explicit comma-separated changed file paths",
        '  --title "<pr title>"   PR title / review objective',
        "  --budget <tokens>      Token budget for compiled context (default: 3000)",
        "  --post-github          Create or update GitHub PR comment via REST API",
        "  --out <file>           Write formatted Markdown (or JSON with --json) to file",
        "  --json                 Print full structured JSON report to stdout",
      ].join("\n")
    );
    return;
  }

  const envPr = await resolvePrNumberFromEnv();

  const report = await analyzePullRequest({
    repoPath: path.resolve(args.repo),
    baseRef: args.base,
    headRef: args.head,
    changedFiles: args.changed,
    prTitle: args.title ?? envPr.eventPrTitle,
    tokenBudget: args.budget,
  });

  if (args.out) {
    const outPath = path.resolve(args.out);
    await fs.mkdir(path.dirname(outPath), { recursive: true });
    const outBody = args.json
      ? `${JSON.stringify(report, null, 2)}\n`
      : `${report.formattedMarkdown}\n`;
    await fs.writeFile(outPath, outBody, "utf-8");
  }

  if (args.postGithub) {
    const token = process.env.GITHUB_TOKEN;
    const repository = process.env.GITHUB_REPOSITORY;
    const prNumber = envPr.prNumber;

    if (!token || !repository || !prNumber) {
      throw new Error(
        "--post-github requires GITHUB_TOKEN, GITHUB_REPOSITORY, and PR_NUMBER (or GITHUB_EVENT_PATH)."
      );
    }

    const res = await postOrUpdateGitHubComment(report.formattedMarkdown, {
      token,
      repository,
      prNumber,
    });
    console.error(
      `[ctx-pr-bot] GitHub PR #${prNumber} comment ${res.action} (id=${res.commentId}): ${res.url}`
    );
  }

  if (args.json) {
    console.log(JSON.stringify(report, null, 2));
  } else {
    console.log(report.formattedMarkdown);
  }
}

main().catch((err) => {
  console.error(err instanceof Error ? err.message : err);
  process.exit(1);
});
