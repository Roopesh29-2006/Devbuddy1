const { createCipheriv, createDecipheriv, randomBytes, scryptSync } = require('node:crypto');

// Numbers that the shop has to show again are encrypted. The key is a setting, not part of the code.
function key() {
  if (!process.env.DATA_KEY) throw new Error('DATA_KEY is not set');
  return scryptSync(process.env.DATA_KEY, 'leaky-shop', 32);
}

function lock(text) {
  const iv = randomBytes(12);
  const cipher = createCipheriv('aes-256-gcm', key(), iv);
  const data = Buffer.concat([cipher.update(text, 'utf8'), cipher.final()]);
  return [iv, cipher.getAuthTag(), data].map((part) => part.toString('base64url')).join('.');
}

function unlock(stored) {
  const [iv, tag, data] = stored.split('.').map((part) => Buffer.from(part, 'base64url'));
  const decipher = createDecipheriv('aes-256-gcm', key(), iv).setAuthTag(tag);
  return Buffer.concat([decipher.update(data), decipher.final()]).toString('utf8');
}

module.exports = { lock, unlock };
