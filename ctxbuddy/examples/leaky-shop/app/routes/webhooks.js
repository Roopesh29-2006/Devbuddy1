const express = require('express');
const { createHmac, timingSafeEqual } = require('node:crypto');
const { one, run } = require('../db');

const router = express.Router();

// The payment provider calls these pages. It signs each message with the secret that both sides know.
function rightlySigned(req) {
  const expected = createHmac('sha256', process.env.WEBHOOK_SECRET || '').update(req.raw ?? '').digest();
  const given = Buffer.from(String(req.headers['x-shop-signature'] ?? '').replace('sha256=', ''), 'hex');
  return Boolean(process.env.WEBHOOK_SECRET) && given.length === expected.length && timingSafeEqual(given, expected);
}

// True for the first message with this number.
function isNew(id) {
  return run('INSERT OR IGNORE INTO messages (id) VALUES (?)', String(id)).changes === 1;
}

router.post('/payment', (req, res) => {
  const { id, orderId, amountCents } = req.body ?? {};
  if (!id || !Number.isInteger(amountCents)) return res.status(400).json({ error: 'no payment' });
  run("UPDATE orders SET paid_cents = paid_cents + ?, status = 'paid' WHERE id = ?", amountCents, Number(orderId));
  res.json({ received: true });
});

router.post('/refund', (req, res) => {
  if (!rightlySigned(req)) return res.status(401).json({ error: 'wrong signature' });
  const { id, orderId, amountCents } = req.body ?? {};
  if (!id || !Number.isInteger(amountCents)) return res.status(400).json({ error: 'no refund' });
  if (one('SELECT id FROM orders WHERE id = ?', Number(orderId)) && isNew(id)) {
    run('UPDATE orders SET refunded_cents = refunded_cents + ? WHERE id = ?', amountCents, Number(orderId));
  }
  res.json({ received: true });
});

module.exports = router;
