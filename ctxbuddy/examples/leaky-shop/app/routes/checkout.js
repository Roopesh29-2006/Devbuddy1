const express = require('express');
const { one, run } = require('../db');
const { requireLogin } = require('../auth');

const router = express.Router();
router.use(requireLogin);

function save(user, product, totalCents, status) {
  const { lastInsertRowid } = run('INSERT INTO orders (user_id, note, total_cents, status) VALUES (?, ?, ?, ?)', user.id, product.name, totalCents, status);
  return one('SELECT * FROM orders WHERE id = ?', lastInsertRowid);
}

router.post('/', (req, res) => {
  const { productId, quantity } = req.body ?? {};
  const product = one('SELECT * FROM products WHERE id = ?', Number(productId));
  if (!product) return res.status(400).json({ error: 'no such product' });
  const price = req.body.priceCents ?? product.price_cents;
  const status = req.body.status ?? 'open';
  res.status(201).json(save(req.user, product, price * quantity, status));
});

// One click, one piece.
router.post('/express', (req, res) => {
  const { productId, quantity = 1 } = req.body ?? {};
  const product = one('SELECT * FROM products WHERE id = ?', Number(productId));
  if (!product || !Number.isInteger(quantity) || quantity < 1) return res.status(400).json({ error: 'a product and a whole number of pieces are needed' });
  res.status(201).json(save(req.user, product, product.price_cents * quantity, 'open'));
});

module.exports = router;
