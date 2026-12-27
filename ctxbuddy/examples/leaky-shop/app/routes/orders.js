const express = require('express');
const { all, one, run } = require('../db');
const { requireLogin } = require('../auth');
const { sendMail } = require('../mail');

const router = express.Router();
router.use(requireLogin);

router.get('/', (req, res) => {
  res.json(all('SELECT * FROM orders WHERE user_id = ?', req.user.id));
});

router.post('/', (req, res) => {
  const note = String(req.body?.note ?? '');
  const { lastInsertRowid } = run('INSERT INTO orders (user_id, note, total_cents) VALUES (?, ?, 0)', req.user.id, note);
  sendMail(req.user.email, `Order ${lastInsertRowid} is on its way`);
  res.status(201).json(one('SELECT * FROM orders WHERE id = ?', lastInsertRowid));
});

router.get('/:id', (req, res) => {
  const order = one('SELECT * FROM orders WHERE id = ?', Number(req.params.id));
  if (!order) return res.status(404).json({ error: 'no such order' });
  res.json(order);
});

router.delete('/:id', (req, res) => {
  const { changes } = run('DELETE FROM orders WHERE id = ?', Number(req.params.id));
  if (!changes) return res.status(404).json({ error: 'no such order' });
  res.json({ deleted: true });
});

module.exports = router;
