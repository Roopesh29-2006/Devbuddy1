import { clamp, inOut, lerp, range } from "./motion";
import proof from "./proof.json";

/**
 * The DevBuddy story, drawn from one recorded run (apps/web/scripts/landing-proof.mjs). A page of a demo shop shows
 * 50 orders with 3 items each. Every small square is one item, every flight is one database call, and calls start and
 * end when they did in the recording, but slowed down. Times under load and verdicts are DevBuddy's.
 *
 * Progress through the scene:
 *   0.00-0.20  the slow page loads, again and again
 *   0.20-0.40  the repeated call is named
 *   0.40-0.62  the page splits into two fixes
 *   0.62-0.84  every order is compared with the original
 *   0.84-1.00  the verdicts
 */
const NAME = [0.2, 0.25] as const;
const SPLIT = [0.4, 0.49] as const;
const COMPARE = [0.63, 0.8] as const;
const VERDICT = [0.82, 0.86] as const;
/** How long a finished page stays before it loads again, in ms. */
const HOLD = 1700;
const AXIS = 800;
const COLS = 10;

const INK = "#fafafa";
const SOFT = "#a1a1aa";
const LINE = "#3f3f46";
const PANEL = "#18181b";
const ITEM = "#38bdf8";
const GOOD = "#6ee7b7";
const BAD = "#fb7185";

type Call = [name: string, start: number, end: number];
interface Load {
  ms: number;
  calls: Call[];
  items: number[];
}
export const SLOW = proof.slow as Load;
export const FIXES = proof.fixes.map((f, i) => ({ ...f, calls: f.calls as Call[], name: i === 0 ? "Fix A" : "Fix B" }));
export const ORDERS = SLOW.items.length;
export const REPEATS = SLOW.calls.filter(([name]) => name === "findItemsByOrder");

interface Lane {
  x: number;
  y: number;
  w: number;
  h: number;
}

function drawLane(c: CanvasRenderingContext2D, lane: Lane, load: Load, t: number, compared: number, now: number, ghost: number) {
  const small = lane.w < 480 || lane.h < 260;
  const tiny = lane.h < 130;
  const dbW = small ? 54 : 92;
  const gap = small ? 44 : lerp(70, 110, clamp((lane.w - 480) / 300));
  const top = tiny ? 22 : small ? 30 : 50;
  const bottom = tiny ? 10 : small ? 32 : 52;
  const page = { x: lane.x, y: lane.y + top, w: lane.w - dbW - gap, h: lane.h - top - bottom };
  const dbH = Math.min(page.h, small ? 64 : 100);
  const db = { x: lane.x + lane.w - dbW, y: page.y + page.h / 2 - dbH / 2, h: dbH };
  const rows = ORDERS / COLS;
  const cw = page.w / COLS;
  const ch = page.h / rows;
  const size = Math.min((cw - 8) / 3.9, ch * 0.42, 15);
  const step = size * 1.3;
  const cell = (i: number) => ({ x: page.x + (i % COLS) * cw, y: page.y + Math.floor(i / COLS) * ch });
  const slot = (order: number, k: number) => {
    const p = cell(order);
    return { x: p.x + cw / 2 + (k - 1) * step - size / 2, y: p.y + ch / 2 - size / 2 };
  };
  const mouth = { x: db.x, y: db.y + db.h / 2 };

  // the database, lighter while it works
  const busy = t < load.ms;
  c.fillStyle = PANEL;
  c.strokeStyle = busy ? ITEM : LINE;
  c.lineWidth = 1.5;
  const ry = small ? 6 : 10;
  c.beginPath();
  c.ellipse(db.x + dbW / 2, db.y + db.h - ry, dbW / 2, ry, 0, 0, Math.PI);
  c.lineTo(db.x, db.y + ry);
  c.ellipse(db.x + dbW / 2, db.y + ry, dbW / 2, ry, 0, Math.PI, Math.PI * 2);
  c.closePath();
  c.fill();
  c.stroke();
  c.beginPath();
  c.ellipse(db.x + dbW / 2, db.y + ry, dbW / 2, ry, 0, 0, Math.PI);
  c.stroke();
  c.fillStyle = SOFT;
  c.font = `500 ${small ? 11 : 13}px Archivo, sans-serif`;
  c.textAlign = "center";
  c.fillText(small ? "Data" : "Database", db.x + dbW / 2, db.y + db.h / 2 + ry / 2 + 4);

  // orders arrive with the first call
  const [, , ordersAt] = load.calls[0];
  const known = clamp((t - ordersAt / 2) / (ordersAt / 2));
  for (let i = 0; i < ORDERS; i++) {
    const p = cell(i);
    const here = clamp(known * 2 - i / ORDERS);
    const same = load.items[i] === SLOW.items[i];
    const checked = compared * (ORDERS + 1) > i + 1;
    c.globalAlpha = lerp(0.35, 1, here);
    c.fillStyle = PANEL;
    c.fillRect(p.x + 2, p.y + 2, cw - 4, ch - 4);
    if (checked) {
      const fresh = clamp(1 - (compared * (ORDERS + 1) - i - 1) / 5);
      c.globalAlpha = same ? 0.1 + 0.35 * fresh : 0.22 + 0.1 * Math.sin(now / 260);
      c.fillStyle = same ? GOOD : BAD;
      c.fillRect(p.x + 2, p.y + 2, cw - 4, ch - 4);
      c.globalAlpha = same ? 0.55 : 1;
      c.strokeStyle = same ? GOOD : BAD;
      c.lineWidth = same ? 1 : 1.5;
      c.strokeRect(p.x + 2.5, p.y + 2.5, cw - 5, ch - 5);
      if (!same) {
        for (let k = 0; k < 3; k++) {
          const s = slot(i, k);
          c.strokeRect(s.x + 0.5, s.y + 0.5, size - 1, size - 1);
        }
      }
    }
  }

  // items: one flight for each call that fetched them
  let order = 0;
  c.fillStyle = ITEM;
  for (const [name, a, b] of load.calls.slice(1)) {
    const many = name !== "findItemsByOrder";
    const last = many ? ORDERS : order + 1;
    const f = clamp((t - a) / (b - a));
    if (f <= 0) break;
    const target = many ? { x: page.x + page.w, y: mouth.y } : { x: cell(order).x + cw / 2, y: cell(order).y + ch / 2 };
    if (f < 0.4) {
      // the question goes to the database
      const g = f / 0.4;
      c.globalAlpha = 0.9;
      c.strokeStyle = INK;
      c.lineWidth = 1.5;
      c.beginPath();
      c.moveTo(lerp(target.x, mouth.x, Math.max(0, g - 0.45)), lerp(target.y, mouth.y, Math.max(0, g - 0.45)));
      c.lineTo(lerp(target.x, mouth.x, g), lerp(target.y, mouth.y, g));
      c.stroke();
    } else {
      for (; order < last; order++) {
        for (let k = 0; k < load.items[order]; k++) {
          const s = slot(order, k);
          const g = inOut(clamp(((f - 0.4) / 0.6) * (many ? 1.6 : 1.2) - (many ? (order / ORDERS) * 0.6 : k * 0.1)));
          c.globalAlpha = 1;
          c.fillStyle = ITEM;
          c.fillRect(lerp(mouth.x, s.x, g), lerp(mouth.y, s.y, g) - Math.sin(g * Math.PI) * (small ? 8 : 18), size, size);
        }
      }
    }
    order = last;
  }

  // time: every call is one block
  const barY = page.y + page.h + (tiny ? 4 : small ? 9 : 16);
  const barH = tiny ? 5 : small ? 7 : 12;
  const px = lane.w / AXIS;
  c.globalAlpha = 1;
  c.fillStyle = PANEL;
  c.fillRect(lane.x, barY, lane.w, barH);
  if (ghost > 0) {
    c.globalAlpha = ghost * 0.4;
    c.fillStyle = SOFT;
    c.fillRect(lane.x, barY, SLOW.ms * px, barH);
  }
  c.globalAlpha = 1;
  for (const [name, a, b] of load.calls) {
    if (t <= a) break;
    c.fillStyle = name === "findOrders" ? SOFT : ITEM;
    c.fillRect(lane.x + a * px, barY, Math.max(1, (Math.min(t, b) - a) * px - (lane.w > 480 ? 2 : 1)), barH);
  }
  return { barY, barH, px, small, tiny };
}

export function createProofPainter(c: CanvasRenderingContext2D, settledAtOnce: boolean, slower = 8, pad?: number) {
  let started = 0;
  let wasSplit = false;

  const text = (s: string, x: number, y: number, size: number, color: string, align: CanvasTextAlign = "left", weight = 600) => {
    c.font = `${weight} ${size}px Archivo, sans-serif`;
    c.fillStyle = color;
    c.textAlign = align;
    c.fillText(s, x, y);
  };

  const draw = (p: number, now: number, w: number, h: number) => {
    c.clearRect(0, 0, w, h);
    const side = pad ?? (w < 560 ? 20 : 48);
    const split = inOut(range(p, SPLIT));
    const loose = pad === undefined && w >= 560;
    const area = { x: side, y: loose ? 44 : 4, w: w - side * 2, h: h - (loose ? 88 : pad === undefined ? 16 : 6) };
    if (split > 0.5 !== wasSplit) {
      wasSplit = split > 0.5;
      started = now;
    }
    const compared = range(p, COMPARE);
    const verdict = inOut(range(p, VERDICT));
    const settled = settledAtOnce || compared > 0;
    const load = wasSplit ? FIXES[1] : SLOW;
    let t = (now - started) / slower;
    if (t > load.ms + HOLD / slower) {
      started = now;
      t = 0;
    }
    if (settled) t = Infinity;

    if (split === 0) {
      const lane = { ...area, h: Math.min(area.h, 640) };
      lane.y += (area.h - lane.h) / 2;
      const { barY, barH, px, small, tiny } = drawLane(c, lane, SLOW, t, 0, now, 0);
      text(small ? "Orders page" : "Orders page of a demo shop", lane.x, lane.y + (tiny ? 14 : small ? 20 : 30), small ? 14 : 18, INK);
      text(`${Math.round(Math.min(t, SLOW.ms))} ms`, lane.x + lane.w, lane.y + (tiny ? 15 : small ? 20 : 32), small ? 18 : 30, t >= SLOW.ms ? BAD : INK, "right");
      const named = range(p, NAME);
      c.globalAlpha = 1 - named;
      if (!tiny) text(`Slowed down ${slower} times`, lane.x, barY + barH + (small ? 15 : 24), small ? 11 : 14, SOFT, "left", 400);
      if (named > 0) {
        // the bracket under the repeated call
        const from = lane.x + REPEATS[0][1] * px;
        const to = lerp(from, lane.x + REPEATS.at(-1)![2] * px, named);
        c.globalAlpha = named;
        c.strokeStyle = ITEM;
        c.lineWidth = 1.5;
        c.beginPath();
        c.moveTo(from, barY + barH + 3);
        c.lineTo(from, barY + barH + 7);
        c.lineTo(to, barY + barH + 7);
        c.lineTo(to, barY + barH + 3);
        c.stroke();
        if (!tiny) text(`${REPEATS.length} times findItemsByOrder`, (from + to) / 2, barY + barH + (small ? 20 : 27), small ? 12 : 15, INK, "center");
      }
      c.globalAlpha = 1;
      return;
    }

    const space = loose ? 36 : 8;
    const half = (area.h - space) / 2;
    FIXES.forEach((fix, i) => {
      // Both start as the one page and move apart.
      const lane = {
        x: area.x,
        w: area.w,
        y: lerp(area.y, area.y + i * (half + space), split),
        h: lerp(area.h, half, split),
      };
      c.save();
      c.globalAlpha = 1;
      const { barY, barH, small, tiny } = drawLane(c, lane, wasSplit ? fix : SLOW, wasSplit ? Math.min(t, 1e6) : 1e6, compared, now, split);
      const y = lane.y + (tiny ? 14 : small ? 20 : 32);
      c.globalAlpha = split;
      text(fix.name, lane.x, y, small ? 14 : 20, INK);
      const nameW = c.measureText(fix.name).width;
      c.globalAlpha = split * (1 - (small ? verdict : 0));
      text(`${Math.round(fix.p95)} ms with ${proof.users} users`, small ? lane.x + lane.w : lane.x + nameW + 16, y, small ? 13 : 16, SOFT, small ? "right" : "left", 400);
      if (!small) {
        c.globalAlpha = split;
        text(`One load: ${Math.round(fix.ms)} ms instead of ${Math.round(SLOW.ms)} ms`, lane.x, barY + barH + 22, 14, SOFT, "left", 400);
      }
      if (verdict > 0) {
        const good = fix.verdict === "PROVEN";
        const label = good ? "Proven" : "Broke something";
        const size = tiny ? 11 : small ? 13 : 20;
        c.font = `700 ${size}px Archivo, sans-serif`;
        const tw = c.measureText(label).width + size * 1.4;
        const bh = size * 1.75;
        const s = lerp(1.5, 1, verdict);
        c.globalAlpha = verdict;
        c.translate(lane.x + lane.w - tw / 2, y - size * 0.35);
        c.scale(s, s);
        c.fillStyle = good ? GOOD : BAD;
        c.beginPath();
        c.roundRect(-tw / 2, -bh / 2, tw, bh, 4);
        c.fill();
        text(label, 0, size * 0.35, size, "#09090b", "center", 700);
      }
      c.restore();
    });
  };

  return {
    draw,
    restart: (now: number) => {
      started = now;
    },
  };
}
