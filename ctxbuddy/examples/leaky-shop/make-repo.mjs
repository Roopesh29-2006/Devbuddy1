/** Makes a Git repository of the shop, with one branch per fix and pull request: `node make-repo.mjs <new folder>` */
import { execFileSync } from "node:child_process";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { FIXES, FORGOTTEN, PLANTED, PULLS } from "./fixes.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));

export function makeRepo(dir) {
  if (fs.existsSync(dir) && fs.readdirSync(dir).length > 0) throw new Error(`${dir} is not empty`);
  fs.cpSync(path.join(HERE, "app"), dir, { recursive: true, filter: (f) => !/node_modules|\.db$|[\\/]\.perf/.test(f) });
  const git = (...args) =>
    execFileSync("git", ["-c", "user.name=leaky-shop", "-c", "user.email=shop@example.test", "-c", "core.autocrlf=false", "-c", "commit.gpgsign=false", ...args], { cwd: dir, stdio: ["ignore", "ignore", "pipe"] });
  const change = (edits, name) => {
    for (const [file, from, to] of edits) {
      const at = path.join(dir, file);
      if (from === null) {
        fs.writeFileSync(at, to);
        continue;
      }
      const text = fs.readFileSync(at, "utf-8").replace(/\r\n/g, "\n");
      if (!text.includes(from)) throw new Error(`${name}: "${from}" is not in ${file}`);
      fs.writeFileSync(at, text.replace(from, () => to));
    }
  };
  git("init", "-q", "-b", "main");
  change(PLANTED, "main");
  const [forgotten, text] = FORGOTTEN;
  fs.writeFileSync(path.join(dir, forgotten), text);
  git("add", "-A");
  git("commit", "-qm", "leaky-shop, with planted holes");
  git("rm", "-q", forgotten);
  git("commit", "-qm", "Remove the deploy script");
  for (const fix of [...FIXES, ...PULLS.filter((p) => p.edits)]) {
    git("checkout", "-q", "-b", fix.branch, "main");
    change(fix.edits, fix.branch);
    git("add", "-A");
    git("commit", "-qm", fix.branch);
  }
  git("checkout", "-q", "main");
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  if (!process.argv[2]) throw new Error("node make-repo.mjs <new folder>");
  makeRepo(path.resolve(process.argv[2]));
  console.log(`Made ${path.resolve(process.argv[2])}`);
}
