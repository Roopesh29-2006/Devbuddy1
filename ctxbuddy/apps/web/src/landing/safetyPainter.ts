import { clamp, inOut, lerp, range } from "./motion";
import safety from "./safety.json";

/**
 * SafeBuddy on the first screen, drawn from saved results of a practice shop (apps/web/scripts/landing-safety.mjs).
 * Every line is one real request: it stops at the page's door when it was refused, and goes through when it got in.
 *
 * Progress through the scene:
 *   0.00-0.36  every private page is tried by a visitor who is not logged in, and by another user
 *   0.40-0.60  what user B got from the order pages
 *   0.60-0.80  the same requests against a fix that closes only one of the two
 *   0.80-1.00  and against the fix that closes both
 */
const SCAN = [0, 0.34] as const;
const TURN = [0.36, 0.4] as const;
const ROUNDS = [
  { title: "Before the fix", attack: safety.attack, verdict: "Got in", open: true, at: [0.4, 0.6] },
  ...safety.fixes.map((f, i) => ({
    title: `Fix ${i + 1}`,
    attack: f.attack,
    verdict: f.verdict === "CLOSED" ? "Closed" : "Still open",
    open: f.verdict !== "CLOSED",
    at: [0.6 + i * 0.2, 0.8 + i * 0.2],
  })),
];

const INK = "#152033";
const SOFT = "#4b5a70";
const FAINT = "#aebac7";
const PANEL = "#eef2f5";
const BAD = "#b01c45";
const BAD_PANEL = "#fbe9ee";
const GOOD = "#0a6e53";
const SANS = '"Archivo", sans-serif';
const MONO = '"JetBrains Mono", monospace';

export const TRIES = safety.tries;
export const GOT_IN = TRIES.filter((t) => t.in).length;
const PEOPLE = [
  { as: "nobody", name: "Not logged in" },
  { as: "user B", name: "User B" },
];
const PAGES = [...new Set(TRIES.map((t) => t.page))]
  .map((page) => ({ page, tries: TRIES.map((t, i) => ({ ...t, i })).filter((t) => t.page === page) }))
  .sort((a, b) => a.page.split(" ")[1].localeCompare(b.page.split(" ")[1]));

/** As many pages as fit. The ones where somebody got in stay. */
function fitting(count: number) {
  const spare = PAGES.filter((p) => !p.tries.some((t) => t.in));
  const dropped = new Set(spare.slice(0, Math.max(0, PAGES.length - count)));
  return PAGES.filter((p) => !dropped.has(p));
}

const plain = (answer: string) => answer.replace(/^\{|\}$/g, "").replace(/"/g, "").replace(/,/g, ", ").replace(/:/g, ": ");

export function createSafetyPainter(c: CanvasRenderingContext2D) {
  const text = (value: string, x: number, y: number, font: string, color: string, align: CanvasTextAlign = "left") => {
    c.font = font;
    c.fillStyle = color;
    c.textAlign = align;
    c.fillText(value, x, y);
  };
  /** A request on its way: from a person to the door, and past it when it is let in. */
  const shot = (from: [number, number], door: [number, number], t: number, open: boolean, color: string) => {
    const to = open ? door[0] + 10 : door[0] - 5;
    const x = lerp(from[0], to, t);
    c.strokeStyle = color;
    c.lineWidth = open && t >= 1 ? 2 : 1.5;
    c.beginPath();
    c.moveTo(...from);
    c.bezierCurveTo(lerp(from[0], x, 0.55), from[1], lerp(from[0], x, 0.45), lerp(from[1], door[1], t), x, lerp(from[1], door[1], t));
    c.stroke();
  };
  const person = (name: string, y: number, w: number) => {
    c.fillStyle = PANEL;
    c.beginPath();
    c.roundRect(0, y - 14, w, 28, 6);
    c.fill();
    text(name, w / 2, y + 4.5, `600 12px ${SANS}`, INK, "center");
  };
  const door = (x: number, y: number, h: number, open: boolean, color: string) => {
    c.fillStyle = color;
    const gap = open ? Math.min(9, h * 0.6) : 0;
    c.fillRect(x - 1.5, y - h / 2, 3, (h - gap) / 2);
    c.fillRect(x - 1.5, y + gap / 2, 3, (h - gap) / 2);
  };
  const head = (title: string, status: string, color: string, w: number, short = title) => {
    text(status, w, 22, `640 24px ${SANS}`, color, "right");
    const room = w - c.measureText(status).width - 14;
    c.font = `640 16px ${SANS}`;
    text(c.measureText(title).width > room ? short : title, 0, 20, `640 16px ${SANS}`, INK);
  };

  const scan = (p: number, w: number, h: number) => {
    const top = 44;
    const body = h - top;
    const rowH = Math.max(14, Math.min(20, body / PAGES.length));
    const rows = fitting(Math.floor(body / rowH));
    const boxW = 86;
    const doorX = Math.min(w * 0.36, 150);
    const at = range(p, SCAN) * TRIES.length;
    const reached = TRIES.filter((t, i) => t.in && at >= i + 1).length;
    head(`${PAGES.length} private pages of a practice shop`, `${reached} got in`, reached ? BAD : SOFT, w, `${PAGES.length} private pages`);
    const ys = [top + body * 0.28, top + body * 0.72];
    // The longest address still fits; a letter of this font is 0.6 of its size wide.
    const size = Math.min(11, (w - doorX - 16) / (Math.max(...rows.map((r) => r.page.length)) * 0.6));
    rows.forEach((row, r) => {
      const y = top + (r + 0.5) * rowH;
      const broken = row.tries.some((t) => t.in && at >= t.i + 1);
      if (broken) {
        c.fillStyle = BAD_PANEL;
        c.fillRect(doorX + 6, y - rowH / 2 + 1, w - doorX - 6, rowH - 2);
      }
      for (const t of row.tries) {
        const who = PEOPLE.findIndex((x) => x.as === t.as);
        const age = at - t.i;
        if (age <= 0) continue;
        // A refused request fades again; one that got in stays.
        const alpha = t.in ? 1 : 1 - range(age, [1, 4]) * 0.8;
        c.globalAlpha *= alpha;
        shot([boxW, ys[who]], [doorX, y], inOut(clamp(age)), t.in, t.in ? BAD : FAINT);
        c.globalAlpha /= alpha;
      }
      door(doorX, y, rowH - 4, broken, broken ? BAD : INK);
      text(row.page, doorX + 14, y + 4, `${broken ? 700 : 400} ${size}px ${MONO}`, broken ? BAD : SOFT);
    });
    PEOPLE.forEach((x, i) => person(x.name, ys[i], boxW));
  };

  const wrap = (value: string, width: number, lines: number) => {
    const out: string[] = [];
    let line = "";
    for (const word of value.split(" ")) {
      if (line && c.measureText(`${line} ${word}`).width > width) {
        out.push(line);
        line = word;
      } else line = line ? `${line} ${word}` : word;
    }
    out.push(line);
    return out.length > lines ? [...out.slice(0, lines - 1), `${out[lines - 1]} …`] : out;
  };

  const round = (r: (typeof ROUNDS)[number], p: number, w: number, h: number) => {
    const t = range(p, r.at as [number, number]);
    const top = 44;
    const gap = 12;
    const boxW = 62;
    const doorX = Math.min(w * 0.26, 120);
    const cardH = Math.min((h - top - gap) / 2, 132);
    const middle = top + cardH + gap / 2;
    const done = t > 0.52;
    head(r.title, done ? r.verdict : "", r.open ? BAD : GOOD, w);
    r.attack.forEach((a, i) => {
      const y = top + i * (cardH + gap);
      const fly = inOut(range(t, [0.04 + i * 0.2, 0.2 + i * 0.2]));
      const back = range(t, [0.2 + i * 0.2, 0.28 + i * 0.2]);
      const color = a.in ? BAD : GOOD;
      if (fly > 0) shot([boxW, middle], [doorX, y + cardH / 2], fly, a.in, back > 0 ? (a.in ? BAD : FAINT) : FAINT);
      c.fillStyle = back > 0 && a.in ? BAD_PANEL : PANEL;
      c.beginPath();
      c.roundRect(doorX + 14, y, w - doorX - 14, cardH, 6);
      c.fill();
      door(doorX, y + cardH / 2, cardH, back > 0 && a.in, back > 0 ? color : INK);
      const x = doorX + 28;
      text(a.request, x, y + 23, `700 12px ${MONO}`, INK);
      if (back <= 0) return;
      c.globalAlpha *= back;
      const said = a.in ? (i === 0 ? "User A's order:" : "User A's order is gone:") : "Refused:";
      const line = 17;
      const room = Math.floor((cardH - 34) / line);
      if (room >= 2) text(said, x, y + 23 + line * 1.15, `600 13px ${SANS}`, color);
      c.font = `400 11.5px ${MONO}`;
      wrap(plain(a.answer), w - x - 12, Math.max(1, room - 1)).forEach((l, k) =>
        text(l, x, y + 23 + line * (k + (room >= 2 ? 2.2 : 1.15)), `400 11.5px ${MONO}`, SOFT)
      );
      c.globalAlpha /= back;
    });
    person("User B", middle, boxW);
  };

  return {
    draw(p: number, w: number, h: number) {
      c.clearRect(0, 0, w, h);
      const turn = range(p, TURN);
      if (turn < 1) {
        c.globalAlpha = 1 - turn;
        scan(p, w, h);
      } else {
        const r = ROUNDS.filter((x) => p >= x.at[0]).at(-1) ?? ROUNDS[0];
        c.globalAlpha = range(p, [r.at[0], r.at[0] + 0.01]);
        round(r, p, w, h);
      }
      c.globalAlpha = 1;
    },
  };
}
