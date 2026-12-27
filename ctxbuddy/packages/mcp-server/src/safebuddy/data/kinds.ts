/** Which stored values are private ones that anybody could read. */
import type { Severity } from "@ctx-compile/contract";

interface Kind {
  what: string;
  severity: Severity;
  /** Such a value proves itself; without this, the name of the column has to say it too. */
  alone?: boolean;
  column: RegExp;
  value: (v: string) => boolean;
}

const digits = (v: string): string => v.replace(/[ -]/g, "");

/** The check digit of card numbers. */
function luhn(n: string): boolean {
  let sum = 0;
  for (let i = 0; i < n.length; i++) {
    const d = Number(n[n.length - 1 - i]) * (i % 2 === 1 ? 2 : 1);
    sum += d > 9 ? d - 9 : d;
  }
  return sum % 10 === 0;
}

/** Visa, Mastercard, American Express, Discover, RuPay. */
export const isCard = (v: string): boolean => {
  const n = digits(v);
  return /^(?:4\d{12}(?:\d{3}){0,2}|5[1-5]\d{14}|2[2-7]\d{14}|3[47]\d{13}|6(?:0|4[4-9]|5|52)\d{13,14}|(?:81|82)\d{14})$/.test(n) && luhn(n);
};

/** For reports and packets. */
export const hideCards = (text: string): string => text.replace(/\b(?:\d{13,19}|\d{4}([ -])\d{4}\1\d{4}\1\d{1,7}|\d{4}([ -])\d{6}\2\d{5})\b/g, (n) => (isCard(n) ? "<card number>" : n));

/** The check digits of international bank account numbers. */
const isIban = (v: string): boolean => {
  const n = v.replace(/ /g, "").toUpperCase();
  if (!/^[A-Z]{2}\d{2}[A-Z\d]{11,30}$/.test(n)) return false;
  const numbers = (n.slice(4) + n.slice(0, 4)).replace(/[A-Z]/g, (c) => String(c.charCodeAt(0) - 55));
  return [...numbers].reduce((rest, d) => (rest * 10 + Number(d)) % 97, 0) === 1;
};

export const KINDS: Kind[] = [
  { what: "card numbers", severity: "high", column: /card|(?:^|_)(?:pan|cc)(?:_|$)|payment/, value: isCard },
  { what: "security codes of cards", severity: "high", column: /(?:^|_)(?:cvv2?|cvc2?|security_code|card_code)(?:_|$)/, value: (v) => /^\d{3,4}$/.test(v) },
  { what: "bank account numbers (IBAN)", severity: "high", alone: true, column: /./, value: isIban },
  { what: "bank account numbers", severity: "high", column: /(?:bank|account)_?(?:account)?_?(?:no|num|number)$|bank_account/, value: (v) => /^\d{8,18}$/.test(digits(v)) },
  { what: "social security or tax numbers", severity: "high", column: /ssn|social_sec|tax_id|national_id|itin/, value: (v) => /^\d{3}-?\d{2}-?\d{4}$/.test(v) },
  { what: "Aadhaar numbers", severity: "high", column: /aadha+r|uidai|national_id/, value: (v) => /^\d{12}$/.test(digits(v)) },
  { what: "PAN tax numbers", severity: "high", column: /(?:^|_)pan(?:_|$)|tax_id/, value: (v) => /^[A-Z]{5}\d{4}[A-Z]$/i.test(v) },
  { what: "passport numbers", severity: "high", column: /passport/, value: (v) => /^[A-Z]{0,2}\d{6,9}$/i.test(v) },
];

/** `cardNumber` and `card-number` as `card_number`. */
export const columnWords = (name: string): string => name.replace(/([a-z\d])([A-Z])/g, "$1_$2").replace(/[- ]/g, "_").toLowerCase();

/** A column that would hold one of them, as far as its name says. */
export const namesPrivate = (table: string, column: string): boolean =>
  /card_?(?:no|num|number)|(?:^|_)(?:pan|cvv2?|cvc2?|ssn|iban)(?:_|$)|passport|aadha+r|national_id|tax_id|bank_account|account_?(?:no|num|number)/.test(columnWords(column)) ||
  (/card/.test(columnWords(table)) && /^(?:number|no|num)$/.test(columnWords(column)));

const printable = (s: string): boolean => /^[\x20-\x7e]{4,}$/.test(s);

/** The value itself, and what stands in it when it is only written differently: that is no encryption. */
export function readable(v: string): Array<{ text: string; how: string }> {
  const out = [{ text: v.trim(), how: "as plain text" }];
  const t = v.trim();
  if (/^[A-Za-z\d+/_-]{12,}={0,2}$/.test(t)) {
    const text = Buffer.from(t, "base64").toString("latin1");
    if (printable(text)) out.push({ text, how: "in base64, which everybody can turn back" });
  }
  if (/^(?:[\da-f]{2}){6,}$/i.test(t)) {
    const text = Buffer.from(t, "hex").toString("latin1");
    if (printable(text)) out.push({ text, how: "in hex, which everybody can turn back" });
  }
  return out;
}

/** Ways to write a known value that hide nothing. */
export function disguises(v: string): string[] {
  const n = digits(v);
  const plain = [v, ...(n !== v && n.length >= 8 ? [n] : [])];
  return plain.flatMap((p) => [p, [...p].reverse().join(""), Buffer.from(p).toString("base64").replace(/=+$/, ""), Buffer.from(p).toString("hex")]);
}
