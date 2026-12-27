/**
 * Runs in the app's folder, with the app's own database driver: SafeBuddy has none. Reads the tables and the
 * rights of the app's user, and changes nothing.
 */
import { createRequire } from "node:module";
import path from "node:path";

type Row = Record<string, unknown>;
type Ask = (sql: string) => Promise<Row[]>;

const url = process.env.SAFEBUDDY_DATABASE ?? "";
const rows = Number(process.env.SAFEBUDDY_ROWS ?? 500);
const load = createRequire(path.join(process.cwd(), "package.json"));

function driver(names: string[]): { name: string; module: Row } {
  for (const name of names) {
    try {
      return { name, module: load(name) as Row };
    } catch {
      // not the one this app uses
    }
  }
  throw new Error(`the app has none of these database drivers: ${names.join(", ")}`);
}

interface Client {
  connect(): Promise<void>;
  query(sql: string): Promise<{ rows: Row[] }>;
  end(): Promise<void>;
}

async function connect(): Promise<{ ask: Ask; end: () => Promise<unknown>; mysql: boolean }> {
  if (/^mysql|^mariadb/.test(url)) {
    const { module } = driver(["mysql2/promise"]);
    const db = await (module.createConnection as (u: string) => Promise<{ query(sql: string): Promise<[Row[]]>; end(): Promise<void> }>)(url);
    return { ask: async (sql) => (await db.query(sql))[0], end: () => db.end(), mysql: true };
  }
  const { name, module } = driver(["pg", "postgres"]);
  if (name === "pg") {
    const db = new (module.Client as new (o: Row) => Client)({ connectionString: url });
    await db.connect();
    return { ask: async (sql) => (await db.query(sql)).rows, end: () => db.end(), mysql: false };
  }
  const db = (module as unknown as (u: string) => { unsafe(sql: string): Promise<Row[]>; end(): Promise<void> })(url);
  return { ask: async (sql) => [...(await db.unsafe(sql))], end: () => db.end(), mysql: false };
}

async function rights(ask: Ask, mysql: boolean): Promise<{ name: string; admin: string[] }> {
  if (mysql) {
    const grants = (await ask("SHOW GRANTS")).map((g) => String(Object.values(g)[0]));
    const [{ name }] = await ask("SELECT CURRENT_USER() AS name");
    const everywhere = grants.filter((g) => / ON \*\.\*/.test(g));
    return { name: String(name), admin: ["ALL PRIVILEGES", "SUPER", "CREATE USER", "SHUTDOWN", "FILE"].filter((r) => everywhere.some((g) => new RegExp(`\\b${r}\\b`).test(g))) };
  }
  const [me] = await ask("SELECT rolname AS name, rolsuper, rolcreaterole, rolcreatedb, rolbypassrls FROM pg_roles WHERE rolname = current_user");
  const names: Record<string, string> = { rolsuper: "superuser", rolcreaterole: "may create users", rolcreatedb: "may create databases", rolbypassrls: "ignores row security" };
  return { name: String(me?.name), admin: Object.keys(names).filter((k) => me?.[k] === true).map((k) => names[k]) };
}

async function main(): Promise<unknown> {
  const { ask, end, mysql } = await connect();
  try {
    const q = (n: unknown) => (mysql ? `\`${String(n).replace(/`/g, "``")}\`` : `"${String(n).replace(/"/g, '""')}"`);
    const where = mysql ? "table_schema = DATABASE()" : "table_schema NOT IN ('pg_catalog', 'information_schema')";
    const found = await ask(`SELECT table_schema AS s, table_name AS t, column_name AS c, data_type AS d FROM information_schema.columns WHERE ${where} ORDER BY table_name, ordinal_position`);
    const count: Record<string, number> = {};
    const columns = [];
    for (const { s, t, c, d } of found) {
      const table = `${q(s)}.${q(t)}`;
      count[String(t)] ??= Number((await ask(`SELECT COUNT(*) AS n FROM (SELECT 1 FROM ${table} LIMIT ${rows}) AS some_rows`))[0].n);
      if (!/char|text|int|numeric|decimal|json/i.test(String(d))) continue;
      const values = await ask(`SELECT CAST(${q(c)} AS ${mysql ? "CHAR" : "TEXT"}) AS v FROM ${table} WHERE ${q(c)} IS NOT NULL LIMIT ${rows}`);
      columns.push({ table: String(t), column: String(c), values: values.map((r) => String(r.v)) });
    }
    return { columns, rows: count, user: await rights(ask, mysql) };
  } finally {
    await end();
  }
}

main()
  .catch((e: Error) => ({ error: e.message.replace(/\/\/[^@\s]*@/g, "//<hidden>@") }))
  .then((said) => process.stdout.write(`\nSAFEBUDDY${JSON.stringify(said)}\n`));
