import { clamp, inOut, lerp, range } from "./motion";
import run from "./run.json";

/**
 * Draws the code wall. Every bar is one line of this repository's code, from one recorded run
 * (apps/web/scripts/landing-data.mjs). Progress:
 *   0.00-0.24  reading marks run over the files
 *   0.24-0.46  the marker finds the ten pieces
 *   0.50-0.70  the rest folds away, the marked lines fly to the packet
 *   0.66-0.74  the bars fade, then the code can be read (only with a packet element)
 *   0.76-1.00  the packet moves past
 */
const MARK = [0.24, 0.46] as const;
const FOLD = [0.5, 0.7] as const;
const TEXT = [0.66, 0.74] as const;
const PAN = [0.76, 1] as const;
/** What a visitor who asked for less motion sees: everything marked, nothing folded. */
export const STILL = 0.47;

const INK = "21,32,51";
const YELLOW = "#ffe14a";
const PALE = "#fff3b4";
const labelFont = (h: number) => `500 ${h < 240 ? 10 : 12}px "JetBrains Mono", monospace`;

/** Before the marker works, reading marks run over the files, the way an AI reads without CTXbuddy. */
const READERS = 14;
const READ_END = [0.19, 0.24] as const;
const READ_LINES_PER_SECOND = 420;
const TRAIL = 200;
const OPENING_MS = 1500;
const POINTER_MS = 1400;

export const LINES = run.files.reduce((sum, f) => sum + f.lines.length / 2, 0);
export const PIECES = run.pieces.map((p) => ({ ...p, lines: p.code.split("\n") }));

/** Every kept line: which piece it is in, and which line of which file it came from. */
const KEPT = PIECES.flatMap((p, piece) =>
  p.lines.map((_, i) => ({
    piece,
    i,
    file: p.file,
    line: p.full ? Math.max(0, p.to - p.lines.length + i) : Math.min(p.to, p.from + i) - 1,
  }))
);

interface Box {
  x: number;
  y: number;
  w: number;
  h: number;
}
interface Layout {
  wall: HTMLCanvasElement;
  region: Box;
  colW: number;
  cols: number;
  rows: number;
  lh: number;
  /** Where each kept line starts, and where it ends up. */
  from: Box[];
  bar: { x: number; w: number }[];
  to: Box[];
  labels: (Box & { text: string })[];
  pan: number;
}

interface Elements {
  pin: HTMLElement;
  canvas: HTMLCanvasElement;
  view: HTMLElement;
  /** Where the lines land. Without it they land in a small block in the middle of the view. */
  packet: HTMLElement | null;
}

export function createWallPainter(el: Elements, reduced: boolean) {
  const ctx = el.canvas.getContext("2d")!;
  let layout: Layout | null = null;
  let pointer: { x: number; y: number; time: number }[] = [];
  const born = performance.now();

  const measure = () => {
    const dpr = Math.min(2, window.devicePixelRatio || 1);
    const pinBox = el.pin.getBoundingClientRect();
    const v = el.view.getBoundingClientRect();
    const region: Box = { x: v.left - pinBox.left, y: v.top - pinBox.top, w: v.width, h: v.height };
    el.canvas.width = Math.round(pinBox.width * dpr);
    el.canvas.height = Math.round(pinBox.height * dpr);
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);

    // One long run of lines, poured into columns whose shape stays readable at any size.
    const rowsTotal = LINES + run.files.length * 4;
    const lh = Math.sqrt((region.w * region.h) / (7.5 * rowsTotal));
    const rows = Math.floor(region.h / lh);
    const cols = Math.ceil(rowsTotal / rows);
    const colW = region.w / cols;
    const unit = (colW * 0.84) / 48;
    const at = (row: number) => ({ x: Math.floor(row / rows) * colW, y: (row % rows) * lh });

    const starts: number[] = [];
    let row = 0;
    for (const f of run.files) {
      starts.push(row);
      row += f.lines.length / 2 + 4;
    }
    const keptRows = new Map(KEPT.map((k, i) => [starts[k.file] + k.line, i]));
    const from: Box[] = new Array(KEPT.length);
    const bar: { x: number; w: number }[] = new Array(KEPT.length);
    KEPT.forEach((k, i) => {
      const p = at(starts[k.file] + k.line);
      const shape = run.files[k.file].lines;
      const indent = Math.max(0, shape.charCodeAt(k.line * 2) - 48);
      const len = Math.max(0, shape.charCodeAt(k.line * 2 + 1) - 48);
      from[i] = { x: region.x + p.x, y: region.y + p.y, w: colW * 0.94, h: lh };
      bar[i] = { x: indent * unit, w: Math.min(len, 48 - Math.min(48, indent)) * unit };
    });

    const wall = document.createElement("canvas");
    wall.width = Math.round(region.w * dpr);
    wall.height = Math.round(region.h * dpr);
    const w = wall.getContext("2d")!;
    w.scale(dpr, dpr);
    w.fillStyle = `rgb(${INK})`;
    w.beginPath();
    run.files.forEach((f, fi) => {
      for (let i = 0; i < f.lines.length; i += 2) {
        if (f.lines[i] === " " || keptRows.has(starts[fi] + i / 2)) continue;
        const indent = Math.min(40, f.lines.charCodeAt(i) - 48);
        const len = Math.min(48 - indent, f.lines.charCodeAt(i + 1) - 48);
        const p = at(starts[fi] + i / 2);
        w.rect(p.x + indent * unit, p.y, len * unit, lh * 0.58);
      }
    });
    w.fill();

    // Where the lines land: read from the real text.
    if (el.packet) el.packet.style.transform = "none";
    const block = Math.max(1, Math.round(region.w / 200));
    const perCol = Math.ceil(KEPT.length / block);
    const step = Math.min(13, (region.h * 0.96) / perCol);
    const wide = Math.min(210, region.w / block);
    const inBlock = (i: number): Box => ({
      x: region.x + (region.w - wide * block) / 2 + Math.floor(i / perCol) * wide,
      y: region.y + (region.h - step * perCol) / 2 + (i % perCol) * step,
      w: Math.max(4, Math.min(1, (bar[i].w + bar[i].x) / (48 * unit)) * (wide - 14)),
      h: step - 1.2,
    });
    const to = !el.packet ? KEPT.map((_, i) => inBlock(i)) : [...el.packet.querySelectorAll<HTMLElement>("[data-line]")].map((d) => {
      const r = d.firstElementChild!.getBoundingClientRect();
      return { x: r.left - pinBox.left, y: r.top - pinBox.top, w: r.width, h: r.height };
    });

    ctx.font = labelFont(region.h);
    const labels: Layout["labels"] = [];
    const tall = region.h < 240 ? 14 : 20;
    const apart = tall + (region.h < 240 ? 1 : 3);
    PIECES.forEach((p, pi) => {
      const f = from[KEPT.findIndex((k) => k.piece === pi)];
      const width = ctx.measureText(p.name).width + 12;
      const right = f.x + colW + 5;
      const box = { x: right + width < region.x + region.w - 6 ? right : f.x - width - 5, y: Math.min(f.y, region.y + region.h - tall - 2), w: width, h: tall };
      const move = f.y > region.y + region.h * 0.6 ? -apart : apart;
      for (let tries = 0; tries < 12 && labels.some((l) => l.x < box.x + box.w && l.x + l.w > box.x && l.y < box.y + apart && l.y + apart > box.y); tries++) {
        box.y += move;
      }
      labels.push({ ...box, text: p.name });
    });

    layout = { wall, region, colW, cols, rows, lh, from, bar, to, labels, pan: el.packet ? Math.max(0, el.packet.scrollHeight - region.h) : 0 };
  };

  /** A stretch of lines in yellow, over as many columns as it needs. */
  const paint = (start: number, count: number, alpha: number) => {
    const { region, colW, cols, rows, lh } = layout!;
    ctx.globalAlpha = alpha;
    for (let at = start, left = count; left > 0; ) {
      const row = at % rows;
      const run = Math.min(left, rows - row);
      const col = Math.floor(at / rows) % cols;
      ctx.fillRect(region.x + col * colW, region.y + row * lh, colW * 0.94, run * lh);
      at += run;
      left -= run;
    }
  };
  const read = (p: number, now: number) => {
    const { region, colW, cols, rows, lh } = layout!;
    const all = rows * cols;
    const end = 1 - range(p, READ_END);
    ctx.fillStyle = YELLOW;
    for (let i = 0; i < READERS; i++) {
            const strength = end * clamp((now - born - OPENING_MS * 0.6) / 600);
      if (strength <= 0) continue;
      const speed = READ_LINES_PER_SECOND * (0.75 + ((i * 7) % 5) * 0.12);
      const head = Math.floor((((i * 0.618) % 1) * all + ((now - born) / 1000) * speed) % all);
      const part = TRAIL / 10;
      for (let k = 0; k < 10; k++) paint((head + k * part) % all, part, strength * ((k + 1) / 10) ** 1.6);
    }
    pointer = pointer.filter((m) => now - m.time < POINTER_MS);
    for (const m of pointer) {
      const col = Math.floor((m.x - region.x) / colW);
      const row = Math.floor((m.y - region.y) / lh);
      if (col < 0 || col >= cols || row < 0 || row >= rows) continue;
      paint(col * rows + Math.max(0, row - 7), 14, end * (1 - (now - m.time) / POINTER_MS));
    }
    ctx.globalAlpha = 1;
  };

  const draw = (p: number, now: number) => {
    if (!layout) return;
    const { wall, region, colW, cols, from, bar, to, labels } = layout;
    const opening = reduced ? 1 : clamp((now - born) / OPENING_MS);
    const open = (x: number) => inOut(clamp(opening * 2 - (x - region.x) / region.w));
    const mark = range(p, MARK);
    const fold = range(p, FOLD);
    const bars = el.packet ? 1 - clamp(range(p, TEXT) * 2) : 1;
    const text = el.packet ? clamp(range(p, TEXT) * 2 - 1) : 0;
    ctx.clearRect(0, 0, el.pin.clientWidth, el.pin.clientHeight);
    if (!reduced && p < READ_END[1]) read(p, now);

    // the wall: columns close one after another, like a blind
    if (fold < 1) {
      const sx = wall.width / region.w;
      for (let c = 0; c < cols; c++) {
        const t = inOut(clamp(fold * 2.2 - (c / cols) * 1.2));
        if (t >= 1) continue;
        ctx.globalAlpha = lerp(0.62, 0.26, inOut(clamp(mark * 2))) * (1 - t);
        const width = colW * (1 - t);
        const down = open(region.x + c * colW);
        if (down <= 0) continue;
        ctx.drawImage(wall, c * colW * sx, 0, colW * sx, wall.height * down, region.x + c * colW, region.y, width, region.h * down);
      }
    }

    // the kept lines
    if (text < 1) {
      const total = PIECES.length;
      KEPT.forEach((k, i) => {
        const piece = PIECES[k.piece];
        const on = clamp(mark * (total + 1) - k.piece);
        const fly = inOut(clamp(fold * 1.7 - (i / KEPT.length) * 0.7));
        const a = from[i];
        const b = to[i];
        const x = lerp(a.x, b.x, fly);
        const y = lerp(a.y, b.y, fly);
        const h = lerp(a.h, b.h, fly);
        const lit = on * piece.lines.length > k.i;
        if (lit) {
          ctx.globalAlpha = 1 - text;
          ctx.fillStyle = piece.full ? YELLOW : PALE;
          ctx.fillRect(x, y, lerp(a.w, b.w, fly), h + (fly > 0 ? 0 : 0.4));
        }
        if (bar[i].w > 0) {
          ctx.globalAlpha = (lit ? 0.85 : 0.62) * bars * open(a.x);
          ctx.fillStyle = `rgb(${INK})`;
          ctx.fillRect(x + lerp(bar[i].x, 0, fly), y + h * lerp(0, el.packet ? 0.36 : 0.25, fly), lerp(bar[i].w, b.w, fly), h * lerp(0.58, el.packet ? 0.28 : 0.5, fly));
        }
      });
    }

    // their names, while the marker works
    ctx.font = labelFont(region.h);
    ctx.textBaseline = "middle";
    labels.forEach((l, i) => {
      const alpha = clamp((mark * (labels.length + 1) - i - 0.6) * 3) * (1 - clamp(fold * 5));
      if (alpha <= 0) return;
      ctx.globalAlpha = alpha;
      ctx.fillStyle = `rgb(${INK})`;
      ctx.fillRect(l.x, l.y, l.w, l.h);
      ctx.fillStyle = "#fff";
      ctx.fillText(l.text, l.x + 6, l.y + l.h / 2 + 0.5);
    });
    ctx.globalAlpha = 1;

    if (!reduced && el.packet) {
      el.view.style.setProperty("--sheet-alpha", String(range(p, [0.56, 0.68])));
      el.view.dataset.text = text > 0 ? "1" : "0";
      el.packet.style.transform = `translate3d(0, ${-layout.pan * range(p, PAN)}px, 0)`;
    }
  };

  const move = (e: PointerEvent) => {
    const r = el.pin.getBoundingClientRect();
    pointer.push({ x: e.clientX - r.left, y: e.clientY - r.top, time: performance.now() });
  };
  if (!reduced) el.pin.addEventListener("pointermove", move, { passive: true });
  return { measure, draw, reads: (p: number) => !reduced && p < READ_END[1], stop: () => el.pin.removeEventListener("pointermove", move) };
}
