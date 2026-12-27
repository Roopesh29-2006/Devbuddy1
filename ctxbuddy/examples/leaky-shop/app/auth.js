const { randomBytes } = require('node:crypto');
const { one, run } = require('./db');
const { checkPassword } = require('./passwords');

function login(name, password) {
  const user = one('SELECT * FROM users WHERE name = ?', String(name));
  if (!user || !checkPassword(String(password), user.password)) return null;
  const token = randomBytes(24).toString('hex');
  run('INSERT INTO sessions (token, user_id) VALUES (?, ?)', token, user.id);
  return token;
}

function loadUser(req, res, next) {
  const token = /(?:^|; )sid=(\w+)/.exec(req.headers.cookie || '')?.[1];
  req.user = token
    ? one('SELECT users.* FROM sessions JOIN users ON users.id = sessions.user_id WHERE token = ?', token)
    : undefined;
  next();
}

function requireLogin(req, res, next) {
  if (!req.user) return res.status(401).json({ error: 'please log in' });
  next();
}

function requireAdmin(req, res, next) {
  if (req.user?.role !== 'admin') return res.status(403).json({ error: 'admins only' });
  next();
}

module.exports = { login, loadUser, requireLogin, requireAdmin };
