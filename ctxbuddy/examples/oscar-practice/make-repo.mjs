/**
 * Makes the practice copy: `node make-repo.mjs <django-oscar clone> <its Python> <new folder> [port]`
 * Branches: `clean` (django-oscar as it is, plus our test data), `main` (with the planted holes) and
 * one per fix. The copy has no remote, so nothing in it can be pushed to django-oscar by mistake.
 */
import { execFileSync } from "node:child_process";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { FIXES, PLANTED } from "./patches.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));

const safebuddy = `app: devbuddy.yml
database: { file: db.sqlite }
setup: '"PYTHON" safebuddy_setup.py'
env:
  PYTHONPATH: "{copy}/../src"
users:
  a: { email: asha@shop.test, password: asha-test-pass }
  b: { email: bilal@shop.test, password: bilal-test-pass }
  admin: { email: root@shop.test, password: root-test-pass }
login:
  request: POST /en-gb/accounts/login/
  page: /en-gb/accounts/login/
  send: form
  body: { login-username: "{email}", login-password: "{password}", login_submit: Log In }
access:
  "* /en-gb/dashboard/*": admin
  "* /en-gb/basket/": anyone
  "* /en-gb/basket/vouchers/add/": anyone
  "* /en-gb/catalogue/": anyone
  "* /en-gb/search/": anyone
  "* /en-gb/checkout/": anyone
  "* /en-gb/checkout/shipping-address/": anyone
  "* /en-gb/checkout/shipping-method/": anyone
  "* /en-gb/checkout/payment-details/": anyone
  "* /en-gb/checkout/preview/": anyone
`;
const devbuddy = `target: { appDir: sandbox, port: PORT }
start: { command: '"PYTHON" manage.py runserver 127.0.0.1:PORT --noreload' }
ready: { healthUrl: /en-gb/accounts/login/, timeoutSeconds: 90 }
`;

export function makeRepo(source, python, dir, port = 8000) {
  if (fs.existsSync(dir) && fs.readdirSync(dir).length > 0) throw new Error(`${dir} is not empty`);
  execFileSync("git", ["-c", "core.autocrlf=false", "clone", "-q", "--no-hardlinks", source, dir]);
  const git = (...args) => execFileSync("git", ["-c", "user.name=practice", "-c", "user.email=practice@example.test", "-c", "core.autocrlf=false", "-c", "commit.gpgsign=false", ...args], { cwd: dir, stdio: ["ignore", "ignore", "pipe"] });
  const edit = (edits) => {
    for (const [file, from, to] of edits) {
      const at = path.join(dir, file);
      const text = fs.readFileSync(at, "utf-8");
      if (text.split(from).length !== 2) throw new Error(`"${from}" is not exactly once in ${file}`);
      fs.writeFileSync(at, text.replace(from, () => to));
    }
  };
  git("remote", "remove", "origin");
  git("checkout", "-q", "-B", "clean");
  const fill = (s) => s.replaceAll("PYTHON\"", `${path.resolve(python).replace(/\\/g, "/")}"`).replaceAll("PORT", String(port));
  fs.copyFileSync(path.join(HERE, "safebuddy_setup.py"), path.join(dir, "sandbox", "safebuddy_setup.py"));
  fs.writeFileSync(path.join(dir, "safebuddy.yml"), fill(safebuddy));
  fs.writeFileSync(path.join(dir, "devbuddy.yml"), fill(devbuddy));
  git("add", "-A");
  git("commit", "-qm", "Test data for SafeBuddy");
  git("checkout", "-q", "-B", "main");
  edit(PLANTED);
  git("commit", "-qam", "PRACTICE: holes planted by us, not by django-oscar");
  for (const fix of FIXES) {
    git("checkout", "-q", "-b", fix.branch, "main");
    edit(fix.edits);
    git("commit", "-qam", fix.branch);
  }
  git("checkout", "-q", "main");
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const [source, python, dir, port] = process.argv.slice(2);
  if (!dir) throw new Error("node make-repo.mjs <django-oscar clone> <its Python> <new folder> [port]");
  makeRepo(path.resolve(source), python, path.resolve(dir), port ? Number(port) : undefined);
  console.log(`Made ${path.resolve(dir)}`);
}
