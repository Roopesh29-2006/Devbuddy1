/** `ctx-pr-bot safebuddy`: blocks a pull request that opens a proven security hole. */
import { randomUUID } from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { ContextCompiler } from "@ctx-compile/compiler";
import { checkPull, folderInRepo, mayAttack, openPull, PULL_MARKER, pullText, toSarif, type PullVerdict } from "@ctx-compile/mcp-server/pull-request";
import { postOrUpdateGitHubComment } from "./analyzePr.js";
import { pullRequestOf } from "./event.js";

export const EXIT: Record<PullVerdict, number> = { "NO NEW HOLE": 0, BLOCKED: 1, "NOT CHECKED": 2 };

const HELP = `Usage: ctx-pr-bot safebuddy --base <ref> [options]

Attacks the app before and after a pull request, and blocks the pull request when it opens a proven hole.
Ends with 0 (no new hole), 1 (blocked) or 2 (could not be checked).

  --repo <path>     The project, with safebuddy.yml (default: this folder)
  --base <ref>      The branch it goes into, e.g. origin/main
  --head <ref>      The change (default: HEAD)
  --post-github     Write the result as a comment on the pull request
  --out <file>      Save the result as Markdown
  --sarif <file>    Save new holes for GitHub's Security page`;

export function parseArgs(argv: string[]): Record<string, string | true> {
  const out: Record<string, string | true> = {};
  for (let i = 0; i < argv.length; i++) {
    const name = argv[i].replace(/^--/, "");
    if (["post-github", "help"].includes(name)) out[name] = true;
    else if (["repo", "base", "head", "out", "sarif"].includes(name) && argv[i + 1] && !argv[i + 1].startsWith("--")) out[name] = argv[++i];
    // A misspelt option must not turn into a check of something else.
    else throw new Error(`safebuddy: unexpected argument ${argv[i]}\n\n${HELP}`);
  }
  return out;
}

const save = (file: string, text: string) => {
  fs.mkdirSync(path.dirname(path.resolve(file)), { recursive: true });
  fs.writeFileSync(file, text, "utf-8");
};

export async function safebuddyPull(argv: string[]): Promise<number> {
  const args = parseArgs(argv);
  if (args.help) {
    console.log(HELP);
    return 0;
  }
  if (typeof args.base !== "string") throw new Error(`safebuddy: --base is needed\n\n${HELP}`);
  const onGitHub = process.env.GITHUB_ACTIONS === "true";
  // GitHub takes lines such as "::error::" in the output as orders, and the app's output is not ours.
  const quiet = randomUUID();
  if (onGitHub) console.log(`::stop-commands::${quiet}`);
  try {
    const repoPath = path.resolve(String(args.repo ?? "."));
    const pull = openPull(repoPath, args.base, args.head ? String(args.head) : undefined);
    const refusal = pull.cfg ? mayAttack(repoPath, pull.cfg) : null;
    const result = await checkPull({ ...pull, ...(refusal ? { problem: refusal } : {}) }, { compiler: new ContextCompiler(), say: (l) => console.error(`[safebuddy] ${l}`) });
    const text = pullText(result);
    console.log(text);
    if (args.out) save(String(args.out), text);
    if (args.sarif) save(String(args.sarif), `${JSON.stringify(toSarif([...result.opened, ...result.maybeOld, ...result.possible], folderInRepo(repoPath)), null, 2)}\n`);
    if (process.env.GITHUB_STEP_SUMMARY) fs.appendFileSync(process.env.GITHUB_STEP_SUMMARY, text);
    if (args["post-github"]) {
      const { GITHUB_TOKEN: token, GITHUB_REPOSITORY: repository } = process.env;
      const prNumber = pullRequestOf().prNumber;
      if (!token || !repository || !prNumber) throw new Error("--post-github needs GITHUB_TOKEN, GITHUB_REPOSITORY, and PR_NUMBER or GITHUB_EVENT_PATH.");
      // Without anything to say, only an older comment is brought up to date.
      const news = result.verdict !== "NO NEW HOLE" || result.possible.length + result.lost.length > 0;
      // GitHub takes at most 65,536 characters.
      const done = await postOrUpdateGitHubComment(text.slice(0, 60_000), { token, repository, prNumber, apiBaseUrl: process.env.GITHUB_API_URL, marker: PULL_MARKER, onlyUpdate: !news }).catch((e: Error) => {
        // Pull requests from other people's copies get no right to comment. The result counts all the same.
        console.error(`[safebuddy] The comment could not be written: ${e.message}`);
        return null;
      });
      if (done) console.error(`[safebuddy] Comment ${done.action}: ${done.url}`);
    }
    return EXIT[result.verdict];
  } finally {
    if (onGitHub) console.log(`::${quiet}::`);
  }
}
