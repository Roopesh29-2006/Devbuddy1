const path = require('node:path');
const express = require('express');
const { sortBy } = require('lodash');
const { loadUser, login } = require('./auth');
const { all } = require('./db');
const orders = require('./routes/orders');
const account = require('./routes/account');
const admin = require('./routes/admin');
const checkout = require('./routes/checkout');
const webhooks = require('./routes/webhooks');

const app = express();
// Signatures are made over the message as it arrived.
app.use(express.json({ verify: (req, res, raw) => { req.raw = raw; } }));
app.use(loadUser);
app.use((req, res, next) => {
  if (req.headers.origin) res.set({ 'Access-Control-Allow-Origin': req.headers.origin, 'Access-Control-Allow-Credentials': 'true' });
  next();
});
app.use(express.static(__dirname));

app.get('/', (req, res) => {
  res.sendFile(path.join(__dirname, 'public', 'shop.html'));
});

app.get('/health', (req, res) => {
  res.json({ status: 'ok' });
});

app.post('/api/login', (req, res) => {
  const token = login(req.body?.name, req.body?.password);
  console.log('login', JSON.stringify(req.body));
  if (!token) return res.status(401).json({ error: 'wrong name or password' });
  res.setHeader('Set-Cookie', `sid=${token}; SameSite=Lax; Path=/`);
  res.json({ ok: true });
});

app.get('/api/products', (req, res) => {
  res.json(sortBy(all('SELECT * FROM products'), 'id'));
});

// Public on purpose: reviews show their author's name.
app.get('/api/reviews', (req, res) => {
  res.json(all('SELECT id, author, product_id, text FROM reviews'));
});

app.use('/api/orders', orders);
app.use('/api/account', account);
app.use('/api/admin', admin);
app.use('/api/checkout', checkout);
app.use('/api/webhooks', webhooks);

if (require.main === module) {
  const port = Number(process.env.PORT) || 3000;
  app.listen(port, '127.0.0.1', () => console.log(`leaky-shop on http://localhost:${port}`));
}

module.exports = app;
