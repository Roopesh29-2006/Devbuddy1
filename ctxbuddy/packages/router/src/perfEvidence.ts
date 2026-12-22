import fs from "node:fs/promises";
import path from "node:path";
import { parseEvidencePacket, type EvidencePacket } from "@ctx-compile/contract";

export interface EvidenceListResponse {
  repoPath: string;
  packets: EvidencePacket[];
  skipped: { file: string; error: string }[];
}

const MAX_FILES = 500;
const MAX_BYTES = 2 * 1024 * 1024;

/** Valid evidence packets in <repoPath>/.perf/evidence, newest first (the dashboard's local source). */
export async function listEvidence(repoPath: string): Promise<EvidenceListResponse> {
  const dir = path.join(repoPath, ".perf", "evidence");
  let names: string[] = [];
  try {
    names = (await fs.readdir(dir)).filter((f) => f.endsWith(".json")).sort().reverse().slice(0, MAX_FILES);
  } catch {
    return { repoPath, packets: [], skipped: [] };
  }
  const packets: EvidencePacket[] = [];
  const skipped: { file: string; error: string }[] = [];
  for (const name of names) {
    const file = path.join(dir, name);
    try {
      const st = await fs.stat(file);
      if (!st.isFile() || st.size > MAX_BYTES) {
        skipped.push({ file: name, error: "not a file or too large" });
        continue;
      }
      const r = parseEvidencePacket(await fs.readFile(file, "utf-8"));
      if (r.ok) packets.push(r.packet);
      else skipped.push({ file: name, error: r.error });
    } catch (e) {
      skipped.push({ file: name, error: (e as Error).message });
    }
  }
  packets.sort((a, b) => b.createdAt.localeCompare(a.createdAt));
  return { repoPath, packets, skipped };
}
