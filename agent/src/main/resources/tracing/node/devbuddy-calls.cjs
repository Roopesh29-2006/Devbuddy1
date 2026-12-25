// Which of a request's database calls are the same query: a fingerprint of the query, the same for two calls that
// differ only in their values. Its random key is never saved, so nobody can turn it back into a query. Never
// written: SQL text or values. The Python side (devbuddy_calls.py) works the same way.
"use strict";

const crypto = require("crypto");

const KEY = crypto.randomBytes(16);
const TEXT = /'(?:[^'\\]|\\[^]|'')*'/g;
const COMMENT = /\/\*[^]*?\*\/|--[^\n]*/g;
const NUMBER = /(?<![\w$%:])-?\d+(?:\.\d+)?\b/g;
const LIST = /\(\s*(?:\?|\$\d+|:\w+)(?:\s*,\s*(?:\?|\$\d+|:\w+))*\s*\)/g;
const known = new Map(); // in the app's memory only

function fingerprint(sql) {
  sql = String(sql);
  let f = known.get(sql);
  if (f) return f;
  // texts first: a value may look like a comment
  const plain = sql.replace(TEXT, "?").replace(COMMENT, " ").replace(NUMBER, "?").replace(LIST, "(?)").trim().split(/\s+/).join(" ");
  f = crypto.createHmac("sha256", KEY).update(plain).digest("hex").slice(0, 16);
  if (known.size >= 1000) known.clear();
  known.set(sql, f);
  return f;
}

module.exports = { fingerprint: fingerprint };
