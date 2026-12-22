/**
 * The printed faces of the paper cards, drawn on a canvas so they can be textures on a 3D sheet.
 * Numbers are the measured ones from PRODUCT_CONTEXT.md; illustrative bits are labelled "example".
 */

export const FACE_W = 1024;
export const FACE_H = 1434; // A-series proportions (1 : 1.4)

const SERIF = 'Georgia, "Times New Roman", serif';
const SANS = '"Helvetica Neue", Arial, "Segoe UI", sans-serif';
const MONO = '"JetBrains Mono", Consolas, "Courier New", monospace';

type Ctx = CanvasRenderingContext2D;

function paper(ctx: Ctx, base: string, speckle = 0.05) {
  ctx.fillStyle = base;
  ctx.fillRect(0, 0, FACE_W, FACE_H);
  // fibres and speckle so it reads as paper under the lamp
  const img = ctx.getImageData(0, 0, FACE_W, FACE_H);
  const d = img.data;
  for (let i = 0; i < d.length; i += 4) {
    const n = (Math.random() - 0.5) * 255 * speckle;
    d[i] += n;
    d[i + 1] += n;
    d[i + 2] += n;
  }
  ctx.putImageData(img, 0, 0);
}

function label(ctx: Ctx, text: string, x: number, y: number, color: string, align: CanvasTextAlign = "left") {
  ctx.fillStyle = color;
  ctx.font = `500 26px ${SANS}`;
  ctx.textAlign = align;
  ctx.letterSpacing = "6px";
  ctx.fillText(text.toUpperCase(), x, y);
  ctx.letterSpacing = "0px";
  ctx.textAlign = "left";
}

function wrap(ctx: Ctx, text: string, x: number, y: number, maxW: number, lh: number) {
  const words = text.split(" ");
  let line = "";
  for (const w of words) {
    const t = line ? `${line} ${w}` : w;
    if (ctx.measureText(t).width > maxW && line) {
      ctx.fillText(line, x, y);
      line = w;
      y += lh;
    } else line = t;
  }
  if (line) ctx.fillText(line, x, y);
  return y;
}

function rule(ctx: Ctx, y: number, color: string) {
  ctx.fillStyle = color;
  ctx.fillRect(72, y, FACE_W - 144, 3);
}

/** 01 Diagnose: a cream load report. */
function diagnose(ctx: Ctx) {
  paper(ctx, "#ebe4d6");
  const ink = "#1b1712";
  label(ctx, "Load report", 72, 110, ink);
  label(ctx, "100 users", FACE_W - 72, 110, ink, "right");
  rule(ctx, 140, ink);
  ctx.fillStyle = ink;
  ctx.font = `400 170px ${SERIF}`;
  ctx.fillText("POST", 66, 360);
  ctx.fillText("/checkout", 66, 530);
  label(ctx, "p95, measured", 72, 900, ink);
  ctx.fillStyle = "#c2410c";
  ctx.font = `700 190px ${MONO}`;
  ctx.fillText("1,082", 60, 1090);
  ctx.font = `700 90px ${MONO}`;
  ctx.fillText("ms", 700, 1090);
  rule(ctx, 1170, ink);
  ctx.fillStyle = ink;
  ctx.font = `400 38px ${SANS}`;
  wrap(ctx, "Trace: the same repository call repeats once per cart line (example of an N+1 pattern).", 72, 1240, FACE_W - 144, 52);
}

/** 02 Compile: a black card with the four detail levels. */
function compile(ctx: Ctx) {
  paper(ctx, "#141311", 0.06);
  const ink = "#efe8da";
  const green = "#7dd3a8";
  label(ctx, "Context packet", 72, 110, ink);
  label(ctx, "CTXbuddy", FACE_W - 72, 110, ink, "right");
  rule(ctx, 140, "rgba(239,232,218,0.35)");
  const rows: Array<[string, number]> = [
    ["Full body", 1],
    ["Smart skeleton", 0.62],
    ["Signature", 0.34],
    ["Type stub", 0.14],
  ];
  rows.forEach(([name, w], i) => {
    const y = 270 + i * 150;
    ctx.fillStyle = ink;
    ctx.font = `500 44px ${SANS}`;
    ctx.fillText(name, 72, y);
    ctx.fillStyle = "rgba(239,232,218,0.12)";
    ctx.fillRect(72, y + 28, FACE_W - 144, 26);
    ctx.fillStyle = green;
    ctx.fillRect(72, y + 28, (FACE_W - 144) * w, 26);
  });
  label(ctx, "New input tokens · live A/B", 72, 1010, ink);
  ctx.fillStyle = ink;
  ctx.font = `700 92px ${MONO}`;
  ctx.fillText("86,784", 72, 1130);
  ctx.fillStyle = green;
  ctx.fillText("40,016", 72, 1250);
  ctx.fillStyle = "rgba(239,232,218,0.7)";
  ctx.font = `400 38px ${SANS}`;
  ctx.fillText("54% fewer · 120-file app", 72, 1330);
}

/** 03 Fix: a riso-pink poster about the router. */
function fix(ctx: Ctx) {
  paper(ctx, "#e8467a", 0.07);
  const ink = "#1c0b12";
  label(ctx, "Router decision", 72, 110, ink);
  ctx.fillStyle = ink;
  ctx.font = `900 200px ${SANS}`;
  ctx.fillText("FAST", 60, 360);
  ctx.fillText("OR", 60, 540);
  ctx.font = `900 150px ${SANS}`;
  ctx.fillText("FRONTIER", 60, 700);
  ctx.fillStyle = "rgba(0,0,0,0.16)";
  ctx.fillRect(72, 780, FACE_W - 144, 200);
  ctx.fillStyle = ink;
  ctx.font = `500 36px ${MONO}`;
  ctx.fillText("- for (line : cart)", 100, 850);
  ctx.fillText("-   repo.findById(line.id)", 100, 900);
  ctx.fillText("+ repo.findAllById(ids)", 100, 950);
  ctx.font = `500 40px ${SANS}`;
  wrap(ctx, "Score under 0.55 goes to the cheap model. If its code fails the syntax gate, it escalates to the frontier model.", 72, 1120, FACE_W - 144, 54);
}

/** 04 Prove: a white proof card, green stamp. */
function prove(ctx: Ctx) {
  paper(ctx, "#f2eee5");
  const ink = "#15120e";
  const green = "#15803d";
  label(ctx, "Proof card", 72, 110, ink);
  label(ctx, "POST /checkout", FACE_W - 72, 110, ink, "right");
  rule(ctx, 140, ink);
  // the stamp, slightly rotated like a real one
  ctx.save();
  ctx.translate(250, 300);
  ctx.rotate(-0.06);
  ctx.strokeStyle = green;
  ctx.lineWidth = 10;
  ctx.beginPath();
  ctx.roundRect(-170, -70, 340, 140, 70);
  ctx.stroke();
  ctx.fillStyle = green;
  ctx.font = `800 70px ${SANS}`;
  ctx.textAlign = "center";
  ctx.fillText("PROVEN", 0, 25);
  ctx.restore();
  ctx.textAlign = "left";
  ctx.fillStyle = ink;
  ctx.font = `500 120px ${MONO}`;
  ctx.fillText("1,082 →", 72, 580);
  ctx.fillStyle = green;
  ctx.font = `700 230px ${MONO}`;
  ctx.fillText("142", 60, 820);
  ctx.font = `700 110px ${MONO}`;
  ctx.fillText("ms", 560, 820);
  rule(ctx, 1000, ink);
  ctx.fillStyle = ink;
  ctx.font = `400 42px ${SANS}`;
  ctx.fillText("Tests 4/4 before and after", 72, 1080);
  ctx.fillText("Answers: same status, fields and values", 72, 1145);
  ctx.fillStyle = "rgba(21,18,14,0.6)";
  ctx.fillText("Verdict computed by code, never by the AI", 72, 1210);
}

/** 05 Guard: a blue riso poster, BROKE SOMETHING. */
function guard(ctx: Ctx) {
  paper(ctx, "#2e3fd6", 0.07);
  const ink = "#f3f0ff";
  label(ctx, "Pull request check", 72, 110, ink);
  ctx.fillStyle = ink;
  ctx.font = `900 210px ${SANS}`;
  ctx.fillText("BROKE", 60, 380);
  ctx.fillText("SOME-", 60, 580);
  ctx.fillText("THING", 60, 780);
  ctx.fillStyle = "rgba(0,0,0,0.28)";
  ctx.fillRect(72, 850, FACE_W - 144, 170);
  ctx.fillStyle = ink;
  ctx.font = `500 40px ${MONO}`;
  ctx.fillText("p95 faster, but", 100, 920);
  ctx.fillText("row count: lines [2] → [4]", 100, 980);
  ctx.font = `500 40px ${SANS}`;
  wrap(ctx, "Example: an eager-loading fix that duplicates rows. Faster, and still blocked.", 72, 1150, FACE_W - 144, 54);
}

export const FACE_DRAWERS = [diagnose, compile, fix, prove, guard];

/** Plain back of a sheet. */
export function drawBack(ctx: Ctx, base: string) {
  paper(ctx, base, 0.04);
}

export const BACK_COLORS = ["#e3dccd", "#1a1916", "#d93d6f", "#e9e5dc", "#2737c4"];
