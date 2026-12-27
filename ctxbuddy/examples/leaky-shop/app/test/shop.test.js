// These tests pass with the holes, with the good fixes and with most wrong ones, as in real projects.
const { test, before, after } = require('node:test');
const assert = require('node:assert/strict');
const { spawnSync } = require('node:child_process');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');

process.env.DATA_KEY ??= 'only-for-these-tests';
process.env.SHOP_DB = path.join(os.tmpdir(), `leaky-shop-${process.pid}.db`);
spawnSync(process.execPath, [path.join(__dirname, '..', 'seed.js')], { env: process.env });
const app = require('../server');

let server, base, cookie;
before(async () => {
  server = app.listen(0, '127.0.0.1');
  await new Promise((r) => server.once('listening', r));
  base = `http://127.0.0.1:${server.address().port}`;
  const res = await fetch(`${base}/api/login`, {
    method: 'POST',
    headers: { 'content-type': 'application/json' },
    body: JSON.stringify({ name: 'asha', password: 'asha-test-pass' }),
  });
  cookie = res.headers.get('set-cookie').split(';')[0];
});
after(() => {
  server.close();
  require('../db').db.close();
  fs.rmSync(process.env.SHOP_DB, { force: true });
});

test('products are public', async () => {
  assert.equal((await (await fetch(`${base}/api/products`)).json()).length, 4);
});

test('a customer sees their own orders', async () => {
  const orders = await (await fetch(`${base}/api/orders`, { headers: { cookie } })).json();
  assert.deepEqual(orders.map((o) => o.id), [1, 3]);
});
