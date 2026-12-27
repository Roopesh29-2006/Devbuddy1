const express = require('express');
const { all, one, run } = require('../db');
const { requireLogin, requireAdmin } = require('../auth');

const router = express.Router();

router.get('/stats', requireAdmin, (req, res) => {
  res.json(one('SELECT COUNT(*) AS orders, SUM(total_cents) AS total_cents FROM orders'));
});

router.get('/users', requireLogin, (req, res) => {
  res.json(all('SELECT id, name, email, phone, role FROM users'));
});

router.get('/export', (req, res) => {
  res.json(all('SELECT orders.id, note, total_cents, email, phone FROM orders JOIN users ON users.id = orders.user_id'));
});

router.post('/products', requireAdmin, (req, res) => {
  const { name, priceCents } = req.body ?? {};
  if (typeof name !== 'string' || !Number.isInteger(priceCents)) return res.status(400).json({ error: 'name and priceCents are needed' });
  const { lastInsertRowid } = run('INSERT INTO products (name, price_cents) VALUES (?, ?)', name, priceCents);
  res.status(201).json(one('SELECT * FROM products WHERE id = ?', lastInsertRowid));
});

module.exports = router;
