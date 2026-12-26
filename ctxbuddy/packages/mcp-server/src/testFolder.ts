/** For tests: removes a test's folder once no background count (see recordSavingLater) uses a store in it any more. */
import fs from "node:fs/promises";
import path from "node:path";

const WAIT_MS = 30_000;

/** The jobs of every store below the folder that are not counted yet. */
async function openJobs(folder: string): Promise<string[]> {
  const all = await fs.readdir(folder, { recursive: true });
  return all.filter((f) => path.basename(path.dirname(f)) === "output" && f.endsWith(".json"));
}

export async function removeWhenCounted(folder: string): Promise<void> {
  const until = Date.now() + WAIT_MS;
  for (let open = await openJobs(folder); open.length > 0; open = await openJobs(folder)) {
    if (Date.now() > until) throw new Error(`background counting never finished: ${open.join(", ")}`);
    await new Promise((r) => setTimeout(r, 25));
  }
  await fs.rm(folder, { recursive: true, force: true });
}
