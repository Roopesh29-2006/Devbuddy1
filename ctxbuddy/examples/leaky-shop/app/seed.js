// Makes a new shop.db with three test users. `node seed.js`
const { db, run } = require('./db');
const { hashPassword } = require('./passwords');
const { lock } = require('./vault');

db.exec(`
  DROP TABLE IF EXISTS users; DROP TABLE IF EXISTS sessions; DROP TABLE IF EXISTS products;
  DROP TABLE IF EXISTS orders; DROP TABLE IF EXISTS invoices; DROP TABLE IF EXISTS addresses;
  DROP TABLE IF EXISTS reviews; DROP TABLE IF EXISTS wishlists;
  DROP TABLE IF EXISTS cards; DROP TABLE IF EXISTS donations; DROP TABLE IF EXISTS messages;
  CREATE TABLE users (id INTEGER PRIMARY KEY, name TEXT UNIQUE, email TEXT, phone TEXT, password TEXT, role TEXT DEFAULT 'customer', tax_id TEXT, bank_account TEXT);
  CREATE TABLE sessions (token TEXT PRIMARY KEY, user_id INTEGER);
  CREATE TABLE products (id INTEGER PRIMARY KEY, name TEXT, price_cents INTEGER);
  CREATE TABLE orders (id INTEGER PRIMARY KEY, user_id INTEGER, note TEXT, total_cents INTEGER, status TEXT DEFAULT 'open', paid_cents INTEGER DEFAULT 0, refunded_cents INTEGER DEFAULT 0);
  CREATE TABLE invoices (id INTEGER PRIMARY KEY, user_id INTEGER, number TEXT, total_cents INTEGER);
  CREATE TABLE addresses (id INTEGER PRIMARY KEY, user_id INTEGER, street TEXT, city TEXT);
  CREATE TABLE reviews (id INTEGER PRIMARY KEY, user_id INTEGER, author TEXT, product_id INTEGER, text TEXT);
  CREATE TABLE wishlists (id INTEGER PRIMARY KEY, user_id INTEGER, title TEXT, shared INTEGER);
  CREATE TABLE cards (id INTEGER PRIMARY KEY, user_id INTEGER, holder TEXT, number TEXT);
  CREATE TABLE donations (id INTEGER PRIMARY KEY, user_id INTEGER, amount_cents INTEGER);
  CREATE TABLE messages (id TEXT PRIMARY KEY);
`);

const people = [
  ['asha', 'asha@shop.test', '555-0101', 'customer'],
  ['bilal', 'bilal@shop.test', '555-0102', 'customer'],
  ['root', 'root@shop.test', '555-0100', 'admin'],
];
for (const [i, [name, email, phone, role]] of people.entries()) {
  const taxId = `987-65-432${i}`; // numbers that are never given to anybody
  run('INSERT INTO users (name, email, phone, password, role, tax_id, bank_account) VALUES (?, ?, ?, ?, ?, ?, ?)', name, email, phone, hashPassword(`${name}-test-pass`), role, taxId, lock(`100200300${i}`));
}
// The test numbers of the card companies.
for (const [user, name, number] of [[1, 'asha', '4242424242424242'], [2, 'bilal', '5555555555554444']]) {
  run('INSERT INTO cards (user_id, holder, number) VALUES (?, ?, ?)', user, name, number);
  run('INSERT INTO donations (user_id, amount_cents) VALUES (?, 500)', user);
}
for (const [i, name] of ['Ceramic Mug', 'Canvas Tote', 'Desk Lamp', 'Notebook'].entries()) {
  run('INSERT INTO products (name, price_cents) VALUES (?, ?)', name, 900 + i * 500);
}
for (const [user, name] of [[1, 'asha'], [2, 'bilal'], [1, 'asha'], [2, 'bilal']]) {
  run('INSERT INTO orders (user_id, note, total_cents) VALUES (?, ?, ?)', user, `gift from ${name}`, 1400 * user);
  run('INSERT INTO invoices (user_id, number, total_cents) VALUES (?, ?, ?)', user, `INV-${name}`, 1400 * user);
  run('INSERT INTO addresses (user_id, street, city) VALUES (?, ?, ?)', user, `${user} ${name} street`, 'Guwahati');
  run('INSERT INTO reviews (user_id, author, product_id, text) VALUES (?, ?, ?, ?)', user, name, user, `${name} likes it`);
  run('INSERT INTO wishlists (user_id, title, shared) VALUES (?, ?, 1)', user, `${name}'s birthday list`);
}
console.log('seeded');
