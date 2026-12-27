/** Reads the test database: its texts, and what its user may do. Values stay in this process; no report holds them. */
import path from "node:path";
import { fileURLToPath } from "node:url";
import { runCommand } from "../appSession.js";
import type { TestApp } from "../testApp.js";

export interface Column {
  table: string;
  column: string;
  values: string[];
}

export interface Stored {
  columns: Column[];
  /** Rows in each table; at most `MAX_ROWS` are counted. */
  rows: Map<string, number>;
  /** Who the app is in the database, and which rights of an administrator that user has. Null: the database has no users. */
  user: { name: string; admin: string[] } | null;
}

export const MAX_ROWS = 500;
const HERE = path.dirname(fileURLToPath(import.meta.url));
const ASK_NODE = path.join(HERE, "ask.js");
const ASK_PYTHON = path.join(HERE, "..", "..", "..", "python-guard", "ask_database.py");

const quoted = (name: string): string => `"${name.replace(/"/g, '""')}"`;

async function sqlite(file: string): Promise<Stored> {
  const { DatabaseSync } = await import("node:sqlite").catch(() => {
    throw new Error("reading the SQLite file needs Node 22.13 or newer");
  });
  const db = new DatabaseSync(file, { readOnly: true });
  try {
    const tables = db.prepare("SELECT name, sql FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' AND sql NOT LIKE 'CREATE VIRTUAL%'").all() as Array<{ name: string; sql: string }>;
    const names = tables.map((t) => t.name);
    const noRowid = new Set(tables.filter((t) => /WITHOUT\s+ROWID/i.test(t.sql)).map((t) => t.name));
    const columns: Column[] = [];
    const rows = new Map<string, number>();
    for (const table of names) {
      rows.set(table, Number((db.prepare(`SELECT COUNT(*) AS n FROM (SELECT 1 FROM ${quoted(table)} LIMIT ${MAX_ROWS})`).get() as { n: number }).n));
      for (const { name } of db.prepare(`PRAGMA table_info(${quoted(table)})`).all() as Array<{ name: string }>) {
        // As text: a card number stored as a number can be too long for JavaScript.
        const newest = noRowid.has(table) ? "" : "ORDER BY rowid DESC";
        const found = db.prepare(`SELECT CAST(${quoted(name)} AS TEXT) AS v FROM ${quoted(table)} WHERE typeof(${quoted(name)}) IN ('text', 'integer') ${newest} LIMIT ${MAX_ROWS}`);
        columns.push({ table, column: name, values: (found.all() as Array<{ v: string }>).map((r) => r.v) });
      }
    }
    return { columns, rows, user: null };
  } finally {
    db.close();
  }
}

/** Asks with the driver that the app itself uses, so that SafeBuddy needs none of its own. */
async function throughApp(app: TestApp): Promise<Stored> {
  const command = app.cfg.app.command ?? "";
  const python = /^\s*("[^"]*python[^"]*"|\S*python\S*)/i.exec(command)?.[1] ?? (/uvicorn|flask|gunicorn|manage\.py/.test(command) ? "python" : null);
  let out = "";
  const { database } = app.cfg;
  if (database.kind !== "url") throw new Error("no database address");
  const env = { ...app.env(), SAFEBUDDY_DATABASE: database.url, SAFEBUDDY_ROWS: String(MAX_ROWS) };
  await runCommand(python ? `${python} "${ASK_PYTHON}"` : `"${process.execPath}" "${ASK_NODE}"`, app.dir, env, (t) => (out += t));
  const line = out.split(/\r?\n/).find((l) => l.startsWith("SAFEBUDDY"));
  if (!line) throw new Error("the database did not answer SafeBuddy");
  const said = JSON.parse(line.slice("SAFEBUDDY".length)) as { error?: string; columns: Column[]; rows: Record<string, number>; user: Stored["user"] };
  if (said.error) throw new Error(said.error);
  return { columns: said.columns, rows: new Map(Object.entries(said.rows)), user: said.user };
}

export function readStored(app: TestApp): Promise<Stored> {
  const { database } = app.cfg;
  if (database.kind === "file") return sqlite(path.join(app.dir, database.file));
  return throughApp(app);
}
