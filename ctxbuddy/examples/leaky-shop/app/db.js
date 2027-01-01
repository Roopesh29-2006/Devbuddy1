const path = require('node:path');
const { DatabaseSync } = require('node:sqlite');

const db = new DatabaseSync(process.env.SHOP_DB || path.join(__dirname, 'shop.db'));

const all = (sql, ...values) => db.prepare(sql).all(...values);
const one = (sql, ...values) => db.prepare(sql).get(...values);
const run = (sql, ...values) => db.prepare(sql).run(...values);

module.exports = { db, all, one, run };
