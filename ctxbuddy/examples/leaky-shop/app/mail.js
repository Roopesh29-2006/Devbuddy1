const { createHmac } = require('node:crypto');

const KEY = 'the-key';

// A real shop would send the mail here; this one only signs it.
function sendMail(to, text) {
  if (!KEY) return null;
  return { to, text, signature: createHmac('sha256', KEY).update(text).digest('hex') };
}

module.exports = { sendMail };
