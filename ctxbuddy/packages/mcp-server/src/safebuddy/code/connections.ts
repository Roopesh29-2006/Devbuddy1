/** How the code connects to other computers: as an administrator of the database, or without checking who answers. */
import type { SecurityFinding } from "@ctx-compile/contract";
import { projectFinding } from "../checks/check.js";
import { PRACTICE, readText } from "./keys.js";

const READ = /\.(?:[cm]?[jt]sx?|py|java|kt|go|rb|php|cs|ya?ml|toml|ini|cfg|conf|properties|json|env)$|(?:^|\/)\.env[^/]*$/i;
const HERE = /^(?:localhost|127\.0\.0\.1|\[::1\])$/i;

/** `postgres://root:...@db.example.com/shop` */
const ADDRESS = /\b(?:postgres(?:ql)?|mysql|mariadb|mssql|sqlserver)(?:\+\w+)?:\/\/(postgres|root|sa|admin)(?::[^@\s"'`]*)?@([^\s"'`/:]+)/i;
const USER = /\b(?:db_?|database_?|pg_?|mysql_?)?user(?:name)?["']?\s*[:=]\s*["'](postgres|root|sa)["']/i;
const UNCHECKED = /\brejectUnauthorized["']?\s*:\s*false\b|\bNODE_TLS_REJECT_UNAUTHORIZED\b["'\]]*\s*[:=]\s*["']?0\b|\bverify\s*=\s*False\b|\bCERT_NONE\b/;
const OPEN = /\bsslmode["']?\s*[:=]\s*["']?(?:disable|allow)\b/i;

/** The first line of `file` for each kind. A person decides: such a line can be there for one's own computer only. */
export function connectionFindings(dir: string, files: string[]): SecurityFinding[] {
  const out: SecurityFinding[] = [];
  for (const file of files.filter((f) => READ.test(f) && !PRACTICE.test(f) && !/(?:^|\/)(?:package(?:-lock)?|tsconfig[^/]*)\.json$/.test(f))) {
    const lines = readText(dir, file)?.split(/\r?\n/) ?? [];
    const add = (check: string, asvs: string, line: number, reason: string) => {
      if (!out.some((f) => f.check === check && f.file === file)) out.push(projectFinding({ check, asvs, place: `${file}, connection`, cause: `${check}:${file}`, result: "POSSIBLE", severity: "medium", file, line: line + 1, reason }));
    };
    lines.forEach((l, i) => {
      if (l.length > 2000 || /^\s*(?:#|\/\/|\/?\*)/.test(l)) return;
      const [, name, host] = ADDRESS.exec(l) ?? [];
      const user = name ?? USER.exec(l)?.[1];
      if (user && !(host && HERE.test(host))) add("database-rights", "13.2.2", i, `line ${i + 1} connects to the database as "${user}", which is usually its administrator. The app needs a user of its own that may only read and write its tables`);
      if (UNCHECKED.test(l)) add("connection-settings", "12.3.2", i, `line ${i + 1} turns off the check of who answers, so somebody in between could read and change what is sent`);
      else if (OPEN.test(l) && !/localhost|127\.0\.0\.1/.test(l)) add("connection-settings", "12.3.1", i, `line ${i + 1} connects to the database without encryption`);
    });
  }
  return out;
}
