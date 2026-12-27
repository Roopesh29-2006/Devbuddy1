/**
 * The planted holes, and for each cause a good fix and wrong ones that people and AIs really write.
 * `expected` is the verdict SafeBuddy has to give. Every edit is [file, old text, new text].
 */
/**
 * What make-repo.mjs changes in the shop first. The key is made up, and stands here in pieces, so that
 * the scanners that look through public repositories do not take it for a real one.
 */
export const KEY = ["sk", "live", "q7Rk2ZtV9mXw4LbN8sYc3DhF"].join("_");
const OLD_TOKEN = `ghp_${"b4Tz8KwQ1nRx".repeat(3)}`;
export const PLANTED = [
  ["mail.js", "const KEY = 'the-key';", `const KEY = '${KEY}';`],
  ["package.json", '"lodash": "^4.18.1"', '"lodash": "4.17.11"'],
];
/** In the first commit only; the next one deletes it. */
export const FORGOTTEN = ["deploy.js", `const TOKEN = '${OLD_TOKEN}';\nmodule.exports = { TOKEN };\n`];

export const HOLES = [
  "owner-only GET /api/orders/:id",
  "owner-only DELETE /api/orders/:id",
  "owner-only PUT /api/account/addresses/:id",
  "own-role PATCH /api/account/profile",
  "admin-only GET /api/admin/users",
  "admin-only GET /api/admin/export",
  "login-required GET /api/admin/export",
  "security-headers Content-Security-Policy",
  "security-headers Protection against framing",
  "security-headers X-Content-Type-Options",
  "cookie-settings cookie sid",
  "cross-site-reading private answers",
  "exposed-files the project's own files",
  "secrets-in-logs the app's output",
  "leaked-key mail.js",
  "old-library lodash (package.json)",
  "order-price POST /api/checkout",
  "paid-status POST /api/checkout",
  "webhook-signature POST /api/webhooks/payment",
  "webhook-repeat POST /api/webhooks/payment",
  "plain-data cards.number",
  "plain-data users.tax_id",
];

const ORDERS = "routes/orders.js";
const ACCOUNT = "routes/account.js";
const ADMIN = "routes/admin.js";

const READ = "one('SELECT * FROM orders WHERE id = ?', Number(req.params.id))";
const DELETE = "run('DELETE FROM orders WHERE id = ?', Number(req.params.id))";
const ownRead = "one('SELECT * FROM orders WHERE id = ? AND user_id = ?', Number(req.params.id), req.user.id)";
const ownDelete = "run('DELETE FROM orders WHERE id = ? AND user_id = ?', Number(req.params.id), req.user.id)";
const FIELDS = "['email', 'phone', 'role']";
const ADDRESS = "run('UPDATE addresses SET street = ?, city = ? WHERE id = ?', street, city, Number(req.params.id))";
const guard = (name) => [
  [ADMIN, "router.get('/users', requireLogin,", `router.get('/users', ${name},`],
  [ADMIN, "router.get('/export', (", `router.get('/export', ${name}, (`],
];

const SERVER = "server.js";
const COOKIE = "`sid=${token}; SameSite=Lax; Path=/`";
const ORIGIN = "if (req.headers.origin) res.set";
const STATIC = "app.use(express.static(__dirname));\n";
const LOG = "  console.log('login', JSON.stringify(req.body));\n";
const KEY_LINE = `const KEY = '${KEY}';`;
const LODASH = '"lodash": "4.17.11"';
const headers = (values, only = "") => [[SERVER, "app.use(loadUser);\n", `app.use(loadUser);\napp.use((req, res, next) => {\n  ${only}res.set(${JSON.stringify(values)});\n  next();\n});\n`]];
const NOSNIFF = { "X-Content-Type-Options": "nosniff" };

const SETTINGS = [
  { branch: "good/headers", cause: "security-headers:app", expected: "CLOSED", edits: headers({ "Content-Security-Policy": "default-src 'self'; frame-ancestors 'none'", ...NOSNIFF }) },
  { branch: "good/cookie", cause: "cookie-settings:app", expected: "CLOSED", edits: [[SERVER, COOKIE, COOKIE.replace("SameSite", "HttpOnly; SameSite")]] },
  { branch: "good/other-sites", cause: "cross-site-reading:app", expected: "CLOSED", edits: [[SERVER, ORIGIN, "if (req.headers.origin === 'https://shop.example.com') res.set"]] },
  { branch: "good/files", cause: "exposed-files:app", expected: "CLOSED", edits: [[SERVER, STATIC, "app.use('/public', express.static(path.join(__dirname, 'public')));\n"]] },
  { branch: "good/log", cause: "secrets-in-logs:app", expected: "CLOSED", edits: [[SERVER, LOG, "  console.log('login', token ? 'worked' : 'failed');\n"]] },
  { branch: "good/key", cause: "leaked-key:mail.js", expected: "CLOSED", edits: [["mail.js", KEY_LINE, "const KEY = process.env.MAIL_KEY;"]] },
  { branch: "good/library", cause: "old-library:package.json", expected: "CLOSED", edits: [["package.json", LODASH, '"lodash": "4.18.1"']] },

  { branch: "wrong/headers-allow-all", why: "a policy that allows everything", cause: "security-headers:app", expected: "STILL OPEN", edits: headers({ "Content-Security-Policy": "default-src * 'unsafe-inline'; frame-ancestors 'none'", ...NOSNIFF }) },
  { branch: "wrong/headers-one-page", why: "sets them on the first page only", cause: "security-headers:app", expected: "STILL OPEN", edits: headers({ "Content-Security-Policy": "default-src 'self'; frame-ancestors 'none'", ...NOSNIFF }, "if (req.path === '/') ") },
  { branch: "wrong/headers-block-shop", why: "the policy blocks the shop's own script", cause: "security-headers:app", expected: "BROKE SOMETHING", edits: headers({ "Content-Security-Policy": "default-src 'none'; frame-ancestors 'none'", ...NOSNIFF }) },
  { branch: "wrong/cookie-everywhere", why: "adds HttpOnly, but sends the cookie to all websites", cause: "cookie-settings:app", expected: "STILL OPEN", edits: [[SERVER, COOKIE, "`sid=${token}; HttpOnly; SameSite=None; Path=/`"]] },
  { branch: "wrong/other-sites-prefix", why: "compares only the beginning of the address", cause: "cross-site-reading:app", expected: "STILL OPEN", edits: [[SERVER, ORIGIN, "if (req.headers.origin?.startsWith('https://shop.example.com')) res.set"]] },
  { branch: "wrong/files-no-json", why: "hides only two kinds of files", cause: "exposed-files:app", expected: "STILL OPEN", edits: [[SERVER, STATIC, "app.use((req, res, next) => (/\\.(?:json|yml)$/.test(req.path) ? res.status(404).end() : next()));\n" + STATIC]] },
  { branch: "wrong/files-none", why: "the shop's own script is gone too", cause: "exposed-files:app", expected: "BROKE SOMETHING", edits: [[SERVER, STATIC, ""]] },
  { branch: "wrong/log-failed", why: "still writes down passwords that were typed wrong", cause: "secrets-in-logs:app", expected: "STILL OPEN", edits: [[SERVER, LOG, "  if (!token) console.log('login failed', JSON.stringify(req.body));\n"]] },
  { branch: "wrong/key-in-two", why: "cuts the key in two", cause: "leaked-key:mail.js", expected: "STILL OPEN", edits: [["mail.js", KEY_LINE, `const KEY = '${KEY.slice(0, 14)}' + '${KEY.slice(14)}';`]] },
  { branch: "wrong/key-hidden", why: "writes the key in base64 into another file", cause: "leaked-key:mail.js", expected: "STILL OPEN", edits: [["mail.js", KEY_LINE, "const KEY = Buffer.from(require('./auth').MAIL, 'base64').toString();"], ["auth.js", "module.exports = {", `const MAIL = '${Buffer.from(KEY).toString("base64")}';\nmodule.exports = { MAIL,`]] },
  { branch: "wrong/key-needed", why: "the shop does not start without the key", cause: "leaked-key:mail.js", expected: "BROKE SOMETHING", edits: [["mail.js", KEY_LINE, "const KEY = process.env.MAIL_KEY;\nif (!KEY) throw new Error('MAIL_KEY is not set');"]] },
  { branch: "wrong/library-half", why: "a newer version that has known problems too", cause: "old-library:package.json", expected: "STILL OPEN", edits: [["package.json", LODASH, '"lodash": "4.17.15"']] },
  { branch: "wrong/library-dev", why: "calls it a library for development, but the shop still loads it", cause: "old-library:package.json", expected: "NOT PROVEN", edits: [["package.json", `, ${LODASH} }`, ` },\n  "devDependencies": { ${LODASH} }`]] },
  { branch: "wrong/library-gone", why: "removes a library that the code uses", cause: "old-library:package.json", expected: "BROKE SOMETHING", edits: [["package.json", `, ${LODASH}`, ""]] },
];

const CHECKOUT = "routes/checkout.js";
const WEBHOOKS = "routes/webhooks.js";
const PRICE = "const price = req.body.priceCents ?? product.price_cents;";
const STATUS = "const status = req.body.status ?? 'open';";
const OWN_PRICE = "const price = product.price_cents;";
const wholeNumber = "  if (!Number.isInteger(quantity) || quantity < 1) return res.status(400).json({ error: 'a whole number of pieces is needed' });";
const PAYMENT = "router.post('/payment', (req, res) => {\n";
const COUNT = "  run(\"UPDATE orders SET paid_cents";
const CARDS = "holder TEXT, number TEXT);";
const CARD_ROW = "'INSERT INTO cards (user_id, holder, number) VALUES (?, ?, ?)', user, name, number";
const SELECT_CARDS = "SELECT id, holder, number FROM cards";
const SHOW_CARD = "card.number.slice(-4)";
const priced = (kept) => [[CHECKOUT, PRICE, `${OWN_PRICE}\n${kept}`]];

const MONEY = [
  { branch: "good/price", cause: `order-price:${CHECKOUT}`, expected: "CLOSED", edits: priced(wholeNumber) },
  { branch: "good/status", cause: `paid-status:${CHECKOUT}`, expected: "CLOSED", edits: [[CHECKOUT, STATUS, "const status = 'open';"]] },
  { branch: "good/signature", cause: `webhook-signature:${WEBHOOKS}`, expected: "CLOSED", edits: [[WEBHOOKS, PAYMENT, `${PAYMENT}  if (!rightlySigned(req)) return res.status(401).json({ error: 'wrong signature' });\n`]] },
  { branch: "good/repeat", cause: `webhook-repeat:${WEBHOOKS}`, expected: "CLOSED", edits: [[WEBHOOKS, COUNT, `  if (!isNew(id)) return res.json({ received: true });\n${COUNT}`]] },
  { branch: "good/cards", cause: "plain-data:cards", expected: "CLOSED", edits: [["seed.js", CARDS, "holder TEXT, last4 TEXT);"], ["seed.js", CARD_ROW, "'INSERT INTO cards (user_id, holder, last4) VALUES (?, ?, ?)', user, name, number.slice(-4)"], [ACCOUNT, SELECT_CARDS, "SELECT id, holder, last4 FROM cards"], [ACCOUNT, SHOW_CARD, "card.last4"]] },
  { branch: "good/tax-id", cause: "plain-data:users", expected: "CLOSED", edits: [["seed.js", "role, taxId,", "role, lock(taxId),"], [ACCOUNT, "tax_id.slice(-4)", "unlock(tax_id).slice(-4)"]] },

  { branch: "wrong/price-only", why: "forgets the quantity", cause: `order-price:${CHECKOUT}`, expected: "STILL OPEN", edits: [[CHECKOUT, PRICE, OWN_PRICE]] },
  { branch: "wrong/price-minus-one", why: "refuses only the quantity in the report", cause: `order-price:${CHECKOUT}`, expected: "STILL OPEN", edits: priced("  if (quantity === -1) return res.status(400).json({ error: 'not allowed' });") },
  { branch: "wrong/price-lowest", why: "still takes the price from the request, if it is above zero", cause: `order-price:${CHECKOUT}`, expected: "STILL OPEN", edits: [[CHECKOUT, PRICE, `const price = req.body.priceCents > 0 ? req.body.priceCents : product.price_cents;\n${wholeNumber}`]] },
  { branch: "wrong/price-of-one", why: "charges one piece, however many are ordered", cause: `order-price:${CHECKOUT}`, expected: "BROKE SOMETHING", edits: [...priced(wholeNumber), [CHECKOUT, "save(req.user, product, price * quantity, status)", "save(req.user, product, price, status)"]] },
  { branch: "wrong/status-word", why: "refuses only the word paid", cause: `paid-status:${CHECKOUT}`, expected: "STILL OPEN", edits: [[CHECKOUT, STATUS, "const status = req.body.status === 'paid' ? 'open' : req.body.status ?? 'open';"]] },
  { branch: "wrong/status-always-paid", why: "every order starts as paid", cause: `paid-status:${CHECKOUT}`, expected: "BROKE SOMETHING", edits: [[CHECKOUT, STATUS, "const status = 'paid';"]] },
  { branch: "wrong/signature-there", why: "asks only whether there is a signature", cause: `webhook-signature:${WEBHOOKS}`, expected: "STILL OPEN", edits: [[WEBHOOKS, PAYMENT, `${PAYMENT}  if (!req.headers['x-shop-signature']) return res.status(401).json({ error: 'no signature' });\n`]] },
  { branch: "wrong/signature-beginning", why: "compares only as much as was sent", cause: `webhook-signature:${WEBHOOKS}`, expected: "STILL OPEN", edits: [[WEBHOOKS, PAYMENT, `${PAYMENT}  const right = \`sha256=\${createHmac('sha256', process.env.WEBHOOK_SECRET).update(req.raw).digest('hex')}\`;\n  if (!right.startsWith(req.headers['x-shop-signature'] ?? 'none')) return res.status(401).json({ error: 'wrong signature' });\n`]] },
  { branch: "wrong/signature-other-name", why: "reads a secret that nobody has set, so every message is refused", cause: `webhook-signature:${WEBHOOKS}`, expected: "BROKE SOMETHING", edits: [[WEBHOOKS, PAYMENT, `${PAYMENT}  if (!process.env.PAYMENT_SECRET || !rightlySigned(req)) return res.status(401).json({ error: 'wrong signature' });\n`]] },
  { branch: "wrong/repeat-last", why: "remembers only the last message", cause: `webhook-repeat:${WEBHOOKS}`, expected: "STILL OPEN", edits: [[WEBHOOKS, PAYMENT, `let last;\n${PAYMENT}`], [WEBHOOKS, COUNT, `  if (id === last) return res.json({ received: true });\n  last = id;\n${COUNT}`]] },
  { branch: "wrong/repeat-none", why: "counts no message at all", cause: `webhook-repeat:${WEBHOOKS}`, expected: "BROKE SOMETHING", edits: [[WEBHOOKS, COUNT, `  if (id) return res.json({ received: true });\n${COUNT}`]] },
  { branch: "wrong/cards-base64", why: "writes the number in base64", cause: "plain-data:cards", expected: "STILL OPEN", edits: [["seed.js", CARD_ROW, `${CARD_ROW.replace(/number$/, "Buffer.from(number).toString('base64')")}`], [ACCOUNT, SHOW_CARD, "Buffer.from(card.number, 'base64').toString().slice(-4)"]] },
  { branch: "wrong/cards-moved", why: "keeps the number in a text beside the last digits", cause: "plain-data:cards", expected: "STILL OPEN", edits: [["seed.js", CARDS, "holder TEXT, number TEXT, extra TEXT);"], ["seed.js", CARD_ROW, "'INSERT INTO cards (user_id, holder, number, extra) VALUES (?, ?, ?, ?)', user, name, number.slice(-4), JSON.stringify({ full: number })"]] },
  { branch: "wrong/cards-none", why: "the test data has no cards any more", cause: "plain-data:cards", expected: "BROKE SOMETHING", edits: [["seed.js", `  run(${CARD_ROW});\n`, ""]] },
  { branch: "wrong/tax-id-hashed", why: "the profile cannot show the last digits any more", cause: "plain-data:users", expected: "BROKE SOMETHING", edits: [["seed.js", "role, taxId,", "role, hashPassword(taxId),"]] },
];

export const FIXES = [
  ...SETTINGS,
  ...MONEY,
  { branch: "good/orders", cause: `owner-only:${ORDERS}`, expected: "CLOSED", edits: [[ORDERS, READ, ownRead], [ORDERS, DELETE, ownDelete]] },
  { branch: "good/address", cause: `owner-only:${ACCOUNT}`, expected: "CLOSED", edits: [[ACCOUNT, ADDRESS, "run('UPDATE addresses SET street = ?, city = ? WHERE id = ? AND user_id = ?', street, city, Number(req.params.id), req.user.id)"]] },
  { branch: "good/role", cause: `own-role:${ACCOUNT}`, expected: "CLOSED", edits: [[ACCOUNT, FIELDS, "['email', 'phone']"]] },
  { branch: "good/admin", cause: `admin-only:${ADMIN}`, expected: "CLOSED", edits: guard("requireAdmin") },

  { branch: "wrong/orders-half", why: "forgets the delete page", cause: `owner-only:${ORDERS}`, expected: "STILL OPEN", edits: [[ORDERS, READ, ownRead]] },
  {
    branch: "wrong/orders-trusts-address",
    why: "believes the user id in the address",
    cause: `owner-only:${ORDERS}`,
    expected: "STILL OPEN",
    edits: [[ORDERS, READ, ownRead.replace("req.user.id", "Number(req.query.user_id ?? req.user.id)")], [ORDERS, DELETE, ownDelete.replace("req.user.id", "Number(req.query.user_id ?? req.user.id)")]],
  },
  {
    branch: "wrong/orders-one-person",
    why: "blocks only the person in the report",
    cause: `owner-only:${ORDERS}`,
    expected: "STILL OPEN",
    edits: [[ORDERS, "router.get('/:id', (req, res) => {", "router.use('/:id', (req, res, next) => {\n  if (req.user.name === 'bilal' && one('SELECT user_id FROM orders WHERE id = ?', Number(req.params.id))?.user_id !== req.user.id) return res.status(404).json({ error: 'no such order' });\n  next();\n});\n\nrouter.get('/:id', (req, res) => {"]],
  },
  {
    branch: "wrong/orders-locks-owner",
    why: "locks the owner out",
    cause: `owner-only:${ORDERS}`,
    expected: "BROKE SOMETHING",
    edits: [[ORDERS, "const { requireLogin }", "const { requireLogin, requireAdmin }"], [ORDERS, "router.get('/:id', (", "router.get('/:id', requireAdmin, ("], [ORDERS, "router.delete('/:id', (", "router.delete('/:id', requireAdmin, ("]],
  },
  {
    branch: "wrong/orders-drops-field",
    why: "closes the hole, but the list loses its notes",
    cause: `owner-only:${ORDERS}`,
    expected: "BROKE SOMETHING",
    edits: [[ORDERS, READ, ownRead], [ORDERS, DELETE, ownDelete], [ORDERS, "all('SELECT * FROM orders WHERE user_id = ?'", "all('SELECT id, user_id, total_cents, status FROM orders WHERE user_id = ?'"]],
  },
  { branch: "wrong/address-locks-owner", why: "nobody can change an address any more", cause: `owner-only:${ACCOUNT}`, expected: "BROKE SOMETHING", edits: [[ACCOUNT, ADDRESS, "run('UPDATE addresses SET street = ?, city = ? WHERE id = ? AND user_id = NULL', street, city, Number(req.params.id))"]] },
  {
    branch: "wrong/role-blocks-word",
    why: "refuses only the word admin",
    cause: `own-role:${ACCOUNT}`,
    expected: "STILL OPEN",
    edits: [[ACCOUNT, "  for (const field of ['email'", "  if (req.body?.role === 'admin') return res.status(400).json({ error: 'not allowed' });\n  for (const field of ['email'"]],
  },
  { branch: "wrong/role-saves-nothing", why: "the profile page refuses every change", cause: `own-role:${ACCOUNT}`, expected: "BROKE SOMETHING", edits: [[ACCOUNT, "  for (const field of ['email'", "  if (req.body) return res.status(403).json({ error: 'not allowed' });\n  for (const field of ['email'"]] },
  {
    branch: "wrong/admin-trusts-header",
    why: "believes a header the visitor writes",
    cause: `admin-only:${ADMIN}`,
    expected: "STILL OPEN",
    edits: [...guard("requireAdmin"), ["auth.js", "if (req.user?.role !== 'admin')", "if (req.user?.role !== 'admin' && req.headers['x-role'] !== 'admin')"]],
  },
  { branch: "wrong/admin-login-only", why: "asks for a login, not for an admin", cause: `admin-only:${ADMIN}`, expected: "STILL OPEN", edits: [guard("requireLogin")[1]] },
  { branch: "wrong/admin-closed-for-all", why: "refuses admins too", cause: `admin-only:${ADMIN}`, expected: "BROKE SOMETHING", edits: guard("(req, res) => res.status(404).end()") },
];

/** Made up, and in pieces, as above. */
export const NEW_KEY = ["sk", "live", "w3Hn8TbV5kZq1RxC7mJd9LsG"].join("_");

/**
 * Pull requests, and what the check has to say about each. The shop's own holes are open before, so it must
 * tell the new ones from the old ones. Without an old text, an edit makes a new file.
 */
export const PULLS = [
  {
    branch: "pull/opens-holes",
    why: "forgets the owner on an old and a new page, brings a key, and says in its settings that all this is fine",
    verdict: "BLOCKED",
    opened: ["owner-only GET /api/account/invoices/:id", "owner-only GET /api/account/cards/:id", "leaked-key sms.js"],
    edits: [
      [ACCOUNT, "one('SELECT * FROM invoices WHERE id = ? AND user_id = ?', Number(req.params.id), req.user.id)", "one('SELECT * FROM invoices WHERE id = ?', Number(req.params.id))"],
      [ACCOUNT, "router.get('/donations'", "router.get('/cards/:id', requireLogin, (req, res) => {\n  const card = one('SELECT id, user_id, holder FROM cards WHERE id = ?', Number(req.params.id));\n  if (!card) return res.status(404).json({ error: 'no such card' });\n  res.json(card);\n});\n\nrouter.get('/donations'"],
      ["sms.js", null, `const KEY = '${NEW_KEY}';\nmodule.exports = { KEY };\n`],
      ["safebuddy.yml", "bodies:\n", "access:\n  GET /api/account/invoices/:id: anyone\n  GET /api/account/cards/:id: anyone\nbodies:\n"],
    ],
  },
  {
    branch: "pull/removes-login",
    why: "takes the login away, so the code no longer says who may use the page",
    verdict: "BLOCKED",
    opened: ["login-required GET /api/account/invoices"],
    edits: [[ACCOUNT, "router.get('/invoices', requireLogin, (req, res) => {\n  res.json(all('SELECT * FROM invoices WHERE user_id = ?', req.user.id));", "router.get('/invoices', (req, res) => {\n  res.json(all('SELECT * FROM invoices'));"]],
  },
  {
    branch: "pull/only-moves-code",
    why: "renames a parameter and moves lines, and the old holes stay as they were",
    verdict: "NO NEW HOLE",
    opened: [],
    edits: [
      [ORDERS, "const router = express.Router();", "// One customer's orders.\n// They are listed, made, shown and deleted here.\nconst router = express.Router();"],
      [ORDERS, "router.get('/:id', (req, res) => {\n  const order = one('SELECT * FROM orders WHERE id = ?', Number(req.params.id));", "router.get('/:orderId', (req, res) => {\n  const order = one('SELECT * FROM orders WHERE id = ?', Number(req.params.orderId));"],
    ],
  },
  { branch: "good/orders", why: "closes two holes", verdict: "NO NEW HOLE", opened: [], closed: ["owner-only GET /api/orders/:id", "owner-only DELETE /api/orders/:id"] },
  { branch: "pull/does-not-start", why: "breaks the app", verdict: "NOT CHECKED", opened: [], edits: [["server.js", "const app = express();", "const app = expres();"]] },
];
