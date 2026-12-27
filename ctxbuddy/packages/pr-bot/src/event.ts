import fs from "node:fs";

/** The pull request this run is about, from PR_NUMBER or the event that GitHub saved. */
export function pullRequestOf(env: NodeJS.ProcessEnv = process.env): { prNumber: number | null; title?: string } {
  const given = Number(env.PR_NUMBER);
  if (Number.isInteger(given) && given > 0) return { prNumber: given };
  if (!env.GITHUB_EVENT_PATH) return { prNumber: null };
  try {
    const event = JSON.parse(fs.readFileSync(env.GITHUB_EVENT_PATH, "utf-8")) as {
      number?: number;
      pull_request?: { number?: number; title?: string };
    };
    const num = event.pull_request?.number ?? event.number;
    return { prNumber: typeof num === "number" && num > 0 ? num : null, title: event.pull_request?.title };
  } catch {
    return { prNumber: null };
  }
}
