/** The checks that only read: keys, libraries and connections. No app is started, so they need no approval and work for any language. */
import type { SecurityFinding } from "@ctx-compile/contract";
import { copyAt } from "../../proofBase.js";
import { connectionFindings } from "./connections.js";
import { filesIn, keyFindings, placesOf, PRACTICE, readText, type FoundKey, type Place } from "./keys.js";
import { libraryFindings, loads, type LibraryLook, type LookUp } from "./libraries.js";

export const isCodeCause = (cause: string): boolean => /^(?:leaked-key|old-library):/.test(cause);

/** Found by reading the code, without starting the app. */
export const ofCode = (f: SecurityFinding): boolean => /^(?:leaked-key|key-in-history|old-library|connection-settings)$/.test(f.check) || f.page.endsWith(", connection");

export interface CodeLook {
  findings: SecurityFinding[];
  keys: FoundKey[];
  /** Where the keys in `find` stand in this version. */
  places: Place[];
  files: string[];
  libraries: LibraryLook | null;
  /** The first file of the app, for each library in `findLibraries`, that loads it. */
  loadedIn: Map<string, string>;
  notes: string[];
}

export async function lookAtCode(o: {
  repoPath: string;
  commit: string;
  /** False: nothing is sent to the public list. */
  askPublicList: boolean;
  history: boolean;
  part?: "keys" | "libraries";
  find?: FoundKey[];
  findLibraries?: string[];
  lookUp?: LookUp;
}): Promise<CodeLook> {
  const copy = copyAt(o.repoPath, o.commit);
  try {
    const files = await filesIn(copy.cwd);
    const [keys, libraries] = await Promise.all([
      o.part === "libraries" ? null : keyFindings({ ...o, dir: copy.cwd }),
      o.part === "keys" || !o.askPublicList ? null : libraryFindings({ dir: copy.cwd, files, lookUp: o.lookUp }),
    ]);
    return {
      findings: [...(keys?.findings ?? []), ...(libraries?.findings ?? []), ...(o.part ? [] : connectionFindings(copy.cwd, files))],
      keys: keys?.keys ?? [],
      places: placesOf(o.find ?? keys?.keys ?? [], copy.cwd, files),
      files,
      libraries,
      loadedIn: loadedIn(copy.cwd, files, o.findLibraries ?? []),
      notes: [...(keys?.notes ?? []), ...(libraries?.notes ?? []), ...(o.askPublicList || o.part === "keys" ? [] : ["Libraries were not compared with the public list, because that is turned off."])],
    };
  } finally {
    copy.remove();
  }
}

function loadedIn(dir: string, files: string[], names: string[]): Map<string, string> {
  const out = new Map<string, string>();
  if (names.length === 0) return out;
  for (const file of files.filter((f) => /\.(?:[cm]?[jt]sx?|py|vue|svelte)$/.test(f) && !PRACTICE.test(f))) {
    const text = readText(dir, file) ?? "";
    for (const name of names) if (!out.has(name) && loads([name]).test(text)) out.set(name, file);
  }
  return out;
}

/** `lodash (package.json)`: the name in front. */
export const libraryOf = (f: SecurityFinding): string => f.page.replace(/ \([^()]*\)$/, "");

/** The holes of one cause in two versions. A key counts as gone only when it stands nowhere new. */
export async function compareCode(o: { repoPath: string; old: string; fix: string; cause: string; holes: SecurityFinding[]; askPublicList: boolean; lookUp?: LookUp }) {
  const part = o.cause.startsWith("leaked-key:") ? ("keys" as const) : ("libraries" as const);
  const names = part === "libraries" ? [...new Set(o.holes.map(libraryOf))] : [];
  const look = (commit: string, find?: FoundKey[]) => lookAtCode({ ...o, commit, part, find, findLibraries: names, history: false });
  const old = await look(o.old);
  const file = o.cause.slice(o.cause.indexOf(":") + 1);
  const mine = old.keys.filter((k) => k.file === file && k.sure);
  const now = await look(o.fix, mine);
  const before = old.findings.filter((f) => f.cause === o.cause);
  const after = now.findings.filter((f) => f.cause === o.cause);
  const known = new Set(old.places.map((p) => p.file));
  for (const p of now.places.filter((x) => x.file === file || !known.has(x.file))) {
    if (!after.some((f) => f.file === p.file && f.result === "HOLE PROVEN")) {
      after.push({ ...o.holes[0], file: p.file, line: p.line, result: "HOLE PROVEN", reason: `the same key is now in ${p.file}, line ${p.line}` });
    }
  }
  if (part === "libraries") {
    // The same library with a known problem in another list was only moved there.
    const had = new Set(old.findings.filter((f) => f.result === "HOLE PROVEN").map((f) => f.id));
    after.push(...now.findings.filter((f) => f.cause !== o.cause && f.result === "HOLE PROVEN" && !had.has(f.id) && names.includes(libraryOf(f))));
  }
  const stopped = after.find((f) => f.result === "NOT CHECKED" && f.page.startsWith("all libraries"))?.reason;
  /** A library is not gone because nobody writes down any more which version is used. */
  const notKnown = (h: SecurityFinding): string | undefined => {
    const name = libraryOf(h);
    if (!now.files.includes(file)) return `${file} is gone, so nobody knows which versions are installed. Keep it, with newer versions`;
    if (now.libraries?.unknown.has(h.page)) return "it has no exact version any more, so nobody knows which one is installed";
    const user = now.loadedIn.get(name);
    if (user && !now.libraries?.listed.has(name)) return `${user} still loads it, but it is no longer listed as a library that the app runs with`;
    return undefined;
  };
  for (const h of before.filter((f) => f.result === "HOLE PROVEN" && !after.some((a) => a.id === f.id))) {
    const why = part === "keys" ? undefined : (stopped ?? notKnown(h));
    after.push(why ? { ...h, result: "NOT CHECKED", reason: why } : { ...h, result: "SAFE", reason: part === "keys" ? "the key is no longer in the code, also not backwards, in base64, in hex or cut in two" : "the installed version has no known problem, or the library is gone" });
  }
  return {
    before,
    after,
    notes: part === "keys" ? ["The key is still in the Git history, so everybody with the repository can read it. Only a new key ends that: replace it where it was made, and turn the old one off."] : [],
  };
}
