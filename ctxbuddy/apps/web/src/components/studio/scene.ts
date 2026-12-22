import * as THREE from "three";
import { BACK_COLORS, drawBack, FACE_DRAWERS, FACE_H, FACE_W } from "./faces";

/**
 * A dark studio floor seen almost from above, lit by one warm lamp from the upper left. Every chapter has a
 * printed sheet. The whole scene is scrubbed by scroll: a sheet glides in from the top already in the air,
 * touches down, slides slowly across the light, then lifts toward the camera, curls and flies out the top while
 * its shadow detaches and grows on the floor. Scroll back and it all plays in reverse. The scroll position is
 * eased every frame (never stepped), so the motion has weight even when the wheel jumps.
 */

const SHEET_W = 1.0;
const SHEET_H = SHEET_W * (FACE_H / FACE_W);
const FLOOR_Y = 0.012;

/** One key of a sheet's path, by u = (smoothed position − chapter index). */
type Key = { u: number; x: number; y: number; z: number; pitch: number; roll: number; yaw: number; bend: number };

// x, z are offsets from the sheet's own spot; yaw is added to its base yaw. Screen: −z is up, +x is right.
const PATH: Key[] = [
  { u: -0.75, x: -0.55, y: 2.3, z: -4.3, pitch: 0.55, roll: 0.35, yaw: -0.55, bend: 0.32 },
  { u: -0.5, x: -0.25, y: 1.05, z: -2.4, pitch: 0.32, roll: 0.18, yaw: -0.35, bend: 0.2 },
  { u: -0.3, x: -0.06, y: 0.3, z: -0.75, pitch: 0.08, roll: 0.05, yaw: -0.16, bend: 0.07 },
  { u: -0.17, x: 0.0, y: FLOOR_Y, z: -0.22, pitch: 0, roll: 0, yaw: -0.08, bend: 0.0 },
  { u: 0.0, x: 0.03, y: FLOOR_Y, z: -0.04, pitch: 0, roll: 0, yaw: 0, bend: 0.0 },
  { u: 0.2, x: 0.06, y: FLOOR_Y, z: 0.02, pitch: 0, roll: 0, yaw: 0.12, bend: 0.0 },
  { u: 0.32, x: 0.06, y: 0.22, z: 0.12, pitch: -0.18, roll: -0.08, yaw: 0.2, bend: 0.16 },
  { u: 0.48, x: -0.12, y: 0.95, z: -0.3, pitch: -0.5, roll: -0.25, yaw: 0.42, bend: 0.34 },
  { u: 0.75, x: -0.55, y: 2.4, z: -3.3, pitch: -0.85, roll: -0.45, yaw: 0.75, bend: 0.42 },
];

/**
 * The floor is a map: each chapter's sheet lands at its own stop on a winding route, and scrolling flies the
 * camera along the route, so the whole world pans under the lens (down and sideways) as the sheets show up.
 */
const SPOTS = [
  { x: 0.0, z: 0.0, yaw: -0.3 },
  { x: 2.7, z: 2.3, yaw: 0.26 },
  { x: 0.2, z: 5.0, yaw: -0.12 },
  { x: 2.9, z: 7.6, yaw: 0.2 },
  { x: 0.4, z: 10.3, yaw: -0.34 },
];
const STOP_NAMES = ["Diagnose", "Compile", "Fix", "Prove", "Guard"];
const MAP_CENTER = new THREE.Vector3(1.4, 0, 5.2);
const MAP_SIZE = 30;

/** Deterministic random, so the map looks the same on every visit. */
function seeded(seed: number) {
  let a = seed >>> 0;
  return () => {
    a = (a + 0x6d2b79f5) >>> 0;
    let t = a;
    t = Math.imul(t ^ (t >>> 15), t | 1);
    t ^= t + Math.imul(t ^ (t >>> 7), t | 61);
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

/** A flat label painted on the floor, like a stencil on a map. */
function stencil(text: string, sub: string) {
  return canvasTexture((ctx) => {
    ctx.clearRect(0, 0, 512, 160);
    ctx.fillStyle = "rgba(236,226,204,0.9)";
    ctx.font = `700 64px "Helvetica Neue", Arial, sans-serif`;
    ctx.letterSpacing = "6px";
    ctx.fillText(text, 8, 70);
    ctx.font = `500 30px "Helvetica Neue", Arial, sans-serif`;
    ctx.letterSpacing = "8px";
    ctx.fillStyle = "rgba(236,226,204,0.6)";
    ctx.fillText(sub.toUpperCase(), 10, 122);
  }, 512, 160);
}

const rand = (a: number, b: number) => a + Math.random() * (b - a);
const damp = (k: number, dt: number) => 1 - Math.exp(-k * dt);
const CHANNELS = ["x", "y", "z", "pitch", "roll", "yaw", "bend"] as const;

/** Catmull-Rom through the keys, per channel: smooth (C1) at every key, so there are no kinks in the motion. */
function samplePath(u: number): Key {
  const k = PATH;
  if (u <= k[0].u) return k[0];
  if (u >= k[k.length - 1].u) return k[k.length - 1];
  let i = 0;
  while (u > k[i + 1].u) i++;
  const p0 = k[Math.max(0, i - 1)];
  const p1 = k[i];
  const p2 = k[i + 1];
  const p3 = k[Math.min(k.length - 1, i + 2)];
  const t = (u - p1.u) / (p2.u - p1.u);
  const t2 = t * t;
  const t3 = t2 * t;
  const out = { u } as Key;
  for (const c of CHANNELS) {
    const a = p0[c];
    const b = p1[c];
    const d = p2[c];
    const e = p3[c];
    out[c] = 0.5 * (2 * b + (-a + d) * t + (2 * a - 5 * b + 4 * d - e) * t2 + (-a + 3 * b - 3 * d + e) * t3);
  }
  if (out.y < FLOOR_Y) out.y = FLOOR_Y; // the spline must not dip into the floor
  return out;
}

function canvasTexture(draw: (ctx: CanvasRenderingContext2D) => void, w = FACE_W, h = FACE_H) {
  const c = document.createElement("canvas");
  c.width = w;
  c.height = h;
  const ctx = c.getContext("2d", { willReadFrequently: true })!;
  draw(ctx);
  const t = new THREE.CanvasTexture(c);
  t.colorSpace = THREE.SRGBColorSpace;
  return t;
}

/** Warm concrete: slabs, seams, stains and grain. */
function floorTexture() {
  const S = 2048;
  return canvasTexture((ctx) => {
    ctx.fillStyle = "#6f6455";
    ctx.fillRect(0, 0, S, S);
    for (let i = 0; i < 1100; i++) {
      const r = rand(18, 170);
      const g = ctx.createRadialGradient(0, 0, 0, 0, 0, r);
      const a = rand(0.02, 0.07);
      const light = Math.random() > 0.55;
      g.addColorStop(0, light ? `rgba(255,240,215,${a})` : `rgba(18,12,6,${a})`);
      g.addColorStop(1, "rgba(0,0,0,0)");
      ctx.save();
      ctx.translate(rand(0, S), rand(0, S));
      ctx.fillStyle = g;
      ctx.fillRect(-r, -r, r * 2, r * 2);
      ctx.restore();
    }
    ctx.strokeStyle = "rgba(22,15,9,0.42)";
    ctx.lineWidth = 3;
    for (let x = 0; x <= S; x += S / 6) {
      ctx.beginPath();
      ctx.moveTo(x + rand(-3, 3), 0);
      ctx.lineTo(x + rand(-3, 3), S);
      ctx.stroke();
    }
    for (let y = 0; y <= S; y += S / 6) {
      ctx.beginPath();
      ctx.moveTo(0, y);
      ctx.lineTo(S, y + rand(-3, 3));
      ctx.stroke();
    }
    const img = ctx.getImageData(0, 0, S, S);
    for (let i = 0; i < img.data.length; i += 4) {
      const n = (Math.random() - 0.5) * 24;
      img.data[i] += n;
      img.data[i + 1] += n;
      img.data[i + 2] += n;
    }
    ctx.putImageData(img, 0, 0);
  }, S, S);
}

function stripesTexture() {
  return canvasTexture((ctx) => {
    ctx.fillStyle = "#120e0a";
    ctx.fillRect(0, 0, 512, 1024);
    ctx.fillStyle = "#2b2219";
    for (let x = -1024; x < 1024; x += 44) {
      ctx.save();
      ctx.translate(x, 0);
      ctx.rotate(-0.55);
      ctx.fillRect(0, 0, 13, 2400);
      ctx.restore();
    }
  }, 512, 1024);
}

function softBlob(size = 64) {
  return canvasTexture((ctx) => {
    const g = ctx.createRadialGradient(size / 2, size / 2, 0, size / 2, size / 2, size / 2);
    g.addColorStop(0, "rgba(255,255,255,1)");
    g.addColorStop(1, "rgba(255,255,255,0)");
    ctx.fillStyle = g;
    ctx.fillRect(0, 0, size, size);
  }, size, size);
}

/** Billowy smoke: many overlapping soft blobs with darker cores, so a cloud has form. */
function smokeTexture() {
  const S = 256;
  return canvasTexture((ctx) => {
    for (let i = 0; i < 22; i++) {
      const x = rand(60, 196);
      const y = rand(60, 196);
      const r = rand(30, 90);
      const g = ctx.createRadialGradient(x - r * 0.25, y - r * 0.25, 0, x, y, r);
      g.addColorStop(0, "rgba(255,255,255,0.42)");
      g.addColorStop(0.6, "rgba(235,230,220,0.16)");
      g.addColorStop(1, "rgba(255,255,255,0)");
      ctx.fillStyle = g;
      ctx.fillRect(0, 0, S, S);
    }
  }, S, S);
}

class Sheet {
  group = new THREE.Group();
  tilt = new THREE.Group();
  geo = new THREE.PlaneGeometry(SHEET_W, SHEET_H, 20, 28);
  base: Float32Array;
  phase = rand(0, Math.PI * 2);
  lastBend = -1;

  constructor(scene: THREE.Scene, front: THREE.Texture, back: THREE.Texture, private spot: { x: number; z: number; yaw: number }) {
    this.base = (this.geo.attributes.position.array as Float32Array).slice();
    const mf = new THREE.MeshStandardMaterial({ map: front, roughness: 0.78, metalness: 0, side: THREE.FrontSide });
    const mb = new THREE.MeshStandardMaterial({ map: back, roughness: 0.9, metalness: 0, side: THREE.BackSide });
    for (const m of [new THREE.Mesh(this.geo, mf), new THREE.Mesh(this.geo, mb)]) {
      m.castShadow = true;
      m.receiveShadow = true;
      this.tilt.add(m);
    }
    this.group.add(this.tilt);
    this.group.visible = false;
    scene.add(this.group);
  }

  /** Pose from u; returns how high it is (0 on the floor) for the smoke. */
  pose(u: number, t: number, live: number) {
    const vis = u > -0.78 && u < 0.78;
    this.group.visible = vis;
    if (!vis) return 0;
    const k = samplePath(u);
    const air = THREE.MathUtils.clamp((k.y - FLOOR_Y) / 0.6, 0, 1);
    // a sheet in the air never holds still: small flutter, more the higher it is
    const fl = air * live;
    this.group.position.set(
      this.spot.x + k.x + Math.sin(t * 1.7 + this.phase) * 0.03 * fl,
      k.y + Math.sin(t * 2.3 + this.phase) * 0.02 * fl,
      this.spot.z + k.z
    );
    this.group.rotation.set(0, this.spot.yaw + k.yaw + Math.sin(t * 0.9 + this.phase) * 0.04 * fl, 0);
    this.tilt.rotation.set(-Math.PI / 2 + k.pitch + Math.sin(t * 2.1 + this.phase) * 0.06 * fl, k.roll + Math.cos(t * 1.6 + this.phase) * 0.05 * fl, 0);
    this.deform(k.bend, air * live, t);
    return k.y;
  }

  /**
   * The sheet bends along its length: lifting, the far edge trails and curls; resting, the edges curl up a
   * hair. In the air a ripple runs through the paper.
   */
  private deform(bend: number, air: number, t: number) {
    if (air === 0 && Math.abs(bend - this.lastBend) < 1e-4) return; // resting and unchanged: skip the work
    this.lastBend = bend;
    const pos = this.geo.attributes.position.array as Float32Array;
    const hw = SHEET_W / 2;
    const hh = SHEET_H / 2;
    for (let i = 0; i < pos.length; i += 3) {
      const nx = this.base[i] / hw;
      const ny = this.base[i + 1] / hh;
      let z = 0.022 * (nx * nx) + 0.012 * Math.max(0, ny) ** 2; // resting curl
      z += bend * 0.55 * Math.max(0, ny) ** 2.2 - bend * 0.12 * Math.max(0, -ny) ** 2; // trailing curl
      z += air * 0.045 * Math.sin(ny * 2.6 - t * 5.2 + this.phase) * (0.5 + 0.5 * Math.abs(nx));
      pos[i + 2] = z;
    }
    this.geo.attributes.position.needsUpdate = true;
    this.geo.computeVertexNormals();
  }

  dispose(scene: THREE.Scene) {
    scene.remove(this.group);
    this.geo.dispose();
    this.tilt.children.forEach((m) => ((m as THREE.Mesh).material as THREE.Material).dispose());
  }
}

type Cloud = { s: THREE.Sprite; vx: number; vz: number; spin: number; base: number; phase: number };

export type SceneOptions = {
  reduced: boolean;
  /** Where scroll says we should be, 0..n−1 (read every frame). */
  target: () => number;
  /** Called when the nearest chapter changes. */
  onChapter: (i: number) => void;
};

export class StudioScene {
  private renderer: THREE.WebGLRenderer;
  private scene = new THREE.Scene();
  private camera = new THREE.PerspectiveCamera(30, 1, 0.1, 40);
  private light: THREE.SpotLight;
  private clock = new THREE.Clock();
  private raf = 0;
  private sheets: Sheet[] = [];
  private textures: THREE.Texture[] = [];
  private dust: THREE.Points;
  private dustVel: Float32Array;
  private clouds: Cloud[] = [];
  private pointer = new THREE.Vector2(0.5, 0.5);
  private pointerS = new THREE.Vector2(0.5, 0.5);
  private pos = 0; // smoothed chapter position
  private vel = 0;
  private chapter = -1;
  private visible = true;
  private observer: IntersectionObserver;
  private ro: ResizeObserver;
  private look = new THREE.Vector3(0.1, 0, 0.1);
  private lookAt = new THREE.Vector3();
  private camSway = new THREE.Vector3(0, 6.4, 1.6); // set on the first frame
  private tmp = new THREE.Vector3();
  private axis = new THREE.Vector3();
  private dpr = 1;
  private slow = 0; // seconds of slow frames, for adaptive resolution
  private lastPos = NaN;
  private route!: THREE.CatmullRomCurve3;
  private here = new THREE.Vector3(); // the camera's point on the route
  private dist = 6.6; // camera distance, set from the screen's shape
  private lookShift = 0;

  constructor(private host: HTMLElement, private opts: SceneOptions) {
    this.renderer = new THREE.WebGLRenderer({ antialias: true, powerPreference: "high-performance" });
    this.dpr = Math.min(1.5, window.devicePixelRatio || 1);
    this.renderer.setPixelRatio(this.dpr);
    this.renderer.outputColorSpace = THREE.SRGBColorSpace;
    this.renderer.toneMapping = THREE.ACESFilmicToneMapping;
    this.renderer.toneMappingExposure = 1.0;
    this.renderer.shadowMap.enabled = true;
    this.renderer.shadowMap.type = THREE.VSMShadowMap;
    this.renderer.shadowMap.autoUpdate = false;
    this.renderer.domElement.style.display = "block";
    this.renderer.domElement.style.width = "100%";
    this.renderer.domElement.style.height = "100%";
    host.appendChild(this.renderer.domElement);
    this.scene.background = new THREE.Color("#0a0806");
    const maxAniso = this.renderer.capabilities.getMaxAnisotropy();

    // the map floor: one big concrete plane
    const ft = floorTexture();
    ft.anisotropy = maxAniso;
    ft.wrapS = ft.wrapT = THREE.RepeatWrapping;
    ft.repeat.set(MAP_SIZE / 12, MAP_SIZE / 12);
    this.textures.push(ft);
    const floor = new THREE.Mesh(new THREE.PlaneGeometry(MAP_SIZE, MAP_SIZE), new THREE.MeshStandardMaterial({ map: ft, roughness: 0.94 }));
    floor.rotation.x = -Math.PI / 2;
    floor.position.copy(MAP_CENTER);
    floor.receiveShadow = true;
    this.scene.add(floor);

    // the route between the stops, as a chalk dash line
    this.route = new THREE.CatmullRomCurve3(SPOTS.map((p) => new THREE.Vector3(p.x, 0, p.z)), false, "centripetal");
    const trail = new THREE.CatmullRomCurve3(
      [new THREE.Vector3(-1.2, 0, -3.2), ...SPOTS.map((p) => new THREE.Vector3(p.x, 0, p.z)), new THREE.Vector3(-0.8, 0, 13.6)],
      false,
      "centripetal"
    );
    const dashes: number[] = [];
    const len = trail.getLength();
    for (let d = 0; d < len; d += 0.2) {
      const a = trail.getPointAt(d / len);
      const tan = trail.getTangentAt(d / len);
      const nx = -tan.z * 0.016;
      const nz = tan.x * 0.016;
      const b = a.clone().addScaledVector(tan, 0.1);
      dashes.push(a.x + nx, 0.005, a.z + nz, a.x - nx, 0.005, a.z - nz, b.x + nx, 0.005, b.z + nz);
      dashes.push(b.x + nx, 0.005, b.z + nz, a.x - nx, 0.005, a.z - nz, b.x - nx, 0.005, b.z - nz);
    }
    const chalk = new THREE.MeshStandardMaterial({ color: "#b8a888", roughness: 1, side: THREE.DoubleSide, transparent: true, opacity: 0.75 });
    const tg = new THREE.BufferGeometry();
    tg.setAttribute("position", new THREE.Float32BufferAttribute(dashes, 3));
    tg.computeVertexNormals();
    const trailMesh = new THREE.Mesh(tg, chalk);
    trailMesh.receiveShadow = true;
    this.scene.add(trailMesh);

    // each stop: a chalk ring, crop marks and a stencilled number
    SPOTS.forEach((p, i) => {
      const ring = new THREE.Mesh(new THREE.RingGeometry(1.06, 1.08, 96), chalk);
      ring.rotation.x = -Math.PI / 2;
      ring.position.set(p.x, 0.006, p.z);
      ring.receiveShadow = true;
      this.scene.add(ring);
      const tex = stencil(String(i + 1).padStart(2, "0"), STOP_NAMES[i]);
      this.textures.push(tex);
      const label = new THREE.Mesh(
        new THREE.PlaneGeometry(1.0, 0.3125),
        new THREE.MeshStandardMaterial({ map: tex, transparent: true, roughness: 1, depthWrite: false })
      );
      label.rotation.x = -Math.PI / 2;
      const side = i % 2 === 0 ? 1 : -1;
      label.position.set(p.x + side * 1.55 + (side < 0 ? -0.1 : 0.1), 0.007, p.z + 0.75);
      label.receiveShadow = true;
      this.scene.add(label);
    });

    // set dressing scattered over the map: pale boards and dark striped panels, kept off the stops and route
    const rnd = seeded(7);
    const boardMat = new THREE.MeshStandardMaterial({ color: "#8a7f6e", roughness: 0.96 });
    const panelTex = stripesTexture();
    this.textures.push(panelTex);
    const panelMat = new THREE.MeshStandardMaterial({ map: panelTex, roughness: 0.85 });
    const probe = new THREE.Vector3();
    let placed = 0;
    for (let k = 0; k < 400 && placed < 34; k++) {
      const x = MAP_CENTER.x + (rnd() - 0.5) * (MAP_SIZE - 6);
      const z = MAP_CENTER.z + (rnd() - 0.5) * (MAP_SIZE - 6);
      probe.set(x, 0, z);
      let near = Infinity;
      for (let q = 0; q <= 60; q++) near = Math.min(near, trail.getPointAt(q / 60).distanceTo(probe));
      if (near < 1.6) continue;
      const dark = rnd() < 0.3;
      const w = dark ? 0.9 + rnd() * 0.6 : 0.8 + rnd() * 1.1;
      const d = dark ? 2.2 + rnd() * 2.5 : 0.8 + rnd() * 1.6;
      const h = dark ? 0.05 : 0.012;
      const b = new THREE.Mesh(new THREE.BoxGeometry(w, h, d), dark ? panelMat : boardMat);
      b.position.set(x, h / 2, z);
      b.rotation.y = (rnd() - 0.5) * 0.5;
      b.receiveShadow = true;
      this.scene.add(b);
      placed++;
    }

    // the lamp: upper left, so shadows fall to the lower right as in the reference
    this.light = new THREE.SpotLight("#ffd6a0", 170, 0, 0.36, 0.95, 2);
    this.light.position.set(-2.2, 7.2, -2.6);
    this.light.target.position.set(0.35, 0, 0.35);
    this.light.castShadow = true;
    this.light.shadow.mapSize.set(1024, 1024);
    this.light.shadow.bias = -0.0002;
    this.light.shadow.normalBias = 0.015;
    this.light.shadow.radius = 10;
    this.light.shadow.blurSamples = 12;
    this.light.shadow.camera.near = 3;
    this.light.shadow.camera.far = 14;
    this.scene.add(this.light, this.light.target);
    this.scene.add(new THREE.HemisphereLight("#4d4033", "#070504", 0.22));
    const fill = new THREE.DirectionalLight("#6e5a44", 0.18);
    fill.position.set(3, 4, 3);
    this.scene.add(fill);

    // dust motes, lit only inside the beam
    const N = 520;
    const dpos = new Float32Array(N * 3);
    this.dustVel = new Float32Array(N * 3);
    for (let i = 0; i < N; i++) {
      dpos.set([rand(-3, 3), rand(0.1, 4.2), rand(-2.6, 2.6)], i * 3);
      this.dustVel.set([rand(-0.025, 0.025), rand(-0.01, 0.02), rand(-0.025, 0.025)], i * 3);
    }
    const dg = new THREE.BufferGeometry();
    dg.setAttribute("position", new THREE.BufferAttribute(dpos, 3));
    dg.setAttribute("color", new THREE.BufferAttribute(new Float32Array(N * 3), 3));
    const blob = softBlob();
    this.textures.push(blob);
    this.dust = new THREE.Points(
      dg,
      new THREE.PointsMaterial({ size: 0.02, map: blob, vertexColors: true, transparent: true, depthWrite: false, blending: THREE.AdditiveBlending })
    );
    this.scene.add(this.dust);

    // smoke that rolls across the floor around the chapter changes
    const smoke = smokeTexture();
    this.textures.push(smoke);
    for (let i = 0; i < 20; i++) {
      const m = new THREE.SpriteMaterial({ map: smoke, color: "#cdbb9f", transparent: true, depthWrite: false, opacity: 0 });
      const s = new THREE.Sprite(m);
      const sc = rand(1.8, 3.2);
      s.scale.set(sc, sc * rand(0.7, 1), 1);
      s.position.set(rand(-3.5, 3.5), rand(0.15, 1.4), rand(-2.2, 2.2));
      m.rotation = rand(0, Math.PI * 2);
      this.scene.add(s);
      this.clouds.push({ s, vx: rand(0.05, 0.16), vz: rand(-0.03, 0.03), spin: rand(-0.06, 0.06), base: rand(0.5, 1), phase: rand(0, 6) });
    }

    // the sheets
    FACE_DRAWERS.forEach((draw, i) => {
      const front = canvasTexture(draw);
      front.anisotropy = maxAniso;
      const back = canvasTexture((ctx) => drawBack(ctx, BACK_COLORS[i]), 256, 358);
      this.textures.push(front, back);
      this.sheets.push(new Sheet(this.scene, front, back, SPOTS[i]));
    });

    this.pos = this.opts.target();
    this.ro = new ResizeObserver(() => this.resize());
    this.ro.observe(host);
    this.resize();
    this.camSway.set(0, this.dist * 0.97, this.dist * 0.24 + this.lookShift);
    this.look.set(0.05, 0, this.lookShift);
    this.observer = new IntersectionObserver((e) => (this.visible = e[0]?.isIntersecting ?? true));
    this.observer.observe(host);
    if (import.meta.env.DEV) (window as unknown as { __studio?: StudioScene }).__studio = this;
    this.loop();
  }

  /** Dev only: average milliseconds of work per frame. */
  frameMs = 0;

  setPointer(x: number, y: number) {
    this.pointer.set(x, y);
  }

  private resize() {
    const w = this.host.clientWidth || 1;
    const h = this.host.clientHeight || 1;
    this.renderer.setSize(w, h, false);
    const aspect = w / h;
    this.camera.aspect = aspect;
    this.camera.fov = aspect < 1 ? 38 : 30;
    this.camera.updateProjectionMatrix();
    // size the sheet to the screen: about 60% of the height on wide screens, limited by the width on narrow ones
    const tan = Math.tan(THREE.MathUtils.degToRad(this.camera.fov / 2));
    const byHeight = SHEET_H / ((aspect < 1 ? 0.5 : 0.57) * 2 * tan);
    const byWidth = 1.3 / ((aspect < 1 ? 0.72 : 0.42) * 2 * tan * aspect);
    this.dist = Math.max(byHeight, byWidth);
    // look a little below the sheet, so it sits above the big title
    this.lookShift = 2 * this.dist * tan * 0.085;
  }

  private loop = () => {
    this.raf = requestAnimationFrame(this.loop);
    const rawDt = this.clock.getDelta();
    const dt = Math.min(1 / 30, rawDt);
    if (!this.visible) return;
    const t0 = performance.now();
    const t = this.clock.elapsedTime;
    const live = this.opts.reduced ? 0 : 1;

    // ease toward the scroll position with a soft spring: weight, a little follow-through, never a step
    const target = this.opts.target();
    if (this.opts.reduced) this.pos = Math.round(target);
    else {
      const k = 26;
      const c = 2 * Math.sqrt(k) * 0.92; // slightly under-damped
      this.vel += ((target - this.pos) * k - this.vel * c) * dt;
      this.pos += this.vel * dt;
    }
    const nearest = Math.max(0, Math.min(this.sheets.length - 1, Math.round(this.pos)));
    if (nearest !== this.chapter) {
      this.chapter = nearest;
      this.opts.onChapter(nearest);
    }

    // the set travels with the scroll: camera and lamp move down the floor together, so the pool of light
    // stays put on screen while the floor, boards and resting sheets slide past like the page
    const n = SPOTS.length;
    this.route.getPoint(THREE.MathUtils.clamp(this.pos / (n - 1), 0, 1), this.here);
    const hx = this.here.x;
    const off = this.here.z;
    this.light.position.set(hx - 2.2, 7.2, -2.6 + off);
    this.light.target.position.set(hx + 0.35, 0, 0.35 + off);

    let lift = 0;
    this.sheets.forEach((s, i) => {
      const y = s.pose(this.pos - i, t, live);
      lift = Math.max(lift, y);
    });

    // smoke: thickest halfway between chapters, and drifting all the time
    const between = 1 - Math.min(1, Math.abs((this.pos % 1) - 0.5) * 2); // 0 at a chapter, 1 halfway
    const density = this.opts.reduced ? 0 : THREE.MathUtils.smoothstep(between, 0.12, 0.9);
    for (const c of this.clouds) {
      const p = c.s.position;
      p.x += c.vx * dt * live + this.vel * 0.12 * dt;
      p.z += c.vz * dt * live;
      if (p.z - off > 2.6) p.z -= 5.2;
      if (p.z - off < -2.6) p.z += 5.2;
      if (p.x - hx > 3.8) p.x -= 7.6;
      if (p.x - hx < -3.8) p.x += 7.6;
      c.s.material.rotation += c.spin * dt * live;
      // lit by the lamp: brighter in the pool
      const d = Math.hypot(p.x - hx - 0.35, p.z - 0.35 - off);
      const lit = 0.35 + 0.65 * Math.max(0, 1 - d / 2.6);
      c.s.material.color.setRGB(1.0 * lit, 0.92 * lit, 0.8 * lit);
      c.s.material.opacity = density * c.base * (0.62 + 0.12 * Math.sin(t * 0.5 + c.phase));
      c.s.visible = c.s.material.opacity > 0.004; // no overdraw when there is no smoke
    }

    // dust
    const dp = this.dust.geometry.attributes.position.array as Float32Array;
    const dc = this.dust.geometry.attributes.color.array as Float32Array;
    const L = this.light.position;
    this.axis.subVectors(this.light.target.position, L).normalize();
    const cMin = Math.cos(0.46);
    const cMax = Math.cos(0.1);
    for (let i = 0; i < dp.length; i += 3) {
      if (live) {
        dp[i] += (this.dustVel[i] + Math.sin(t * 0.3 + i) * 0.006) * dt * 5;
        dp[i + 1] += this.dustVel[i + 1] * dt * 5;
        dp[i + 2] += this.dustVel[i + 2] * dt * 5;
        if (dp[i + 1] > 4.2) dp[i + 1] = 0.1;
        if (dp[i + 1] < 0.08) dp[i + 1] = 4.1;
      }
      if (dp[i] - hx > 3.1) dp[i] -= 6.2;
      if (dp[i] - hx < -3.1) dp[i] += 6.2;
      if (dp[i + 2] - off > 2.6) dp[i + 2] -= 5.2;
      if (dp[i + 2] - off < -2.6) dp[i + 2] += 5.2;
      this.tmp.set(dp[i] - L.x, dp[i + 1] - L.y, dp[i + 2] - L.z).normalize();
      const lit = THREE.MathUtils.smoothstep(this.tmp.dot(this.axis), cMin, cMax);
      const b = (0.03 + lit * 0.75) * (0.7 + 0.3 * Math.sin(t * 1.7 + i));
      dc[i] = b;
      dc[i + 1] = b * 0.86;
      dc[i + 2] = b * 0.68;
    }
    this.dust.geometry.attributes.position.needsUpdate = true;
    this.dust.geometry.attributes.color.needsUpdate = true;

    // camera: almost straight down; it breathes, leans with the pointer, and rises a touch when a sheet lifts
    this.pointerS.lerp(this.pointer, damp(3, dt));
    const mx = (this.pointerS.x - 0.5) * live;
    const my = (this.pointerS.y - 0.5) * live;
    const k = this.dist / 6.6; // sway scales with how close the camera is
    this.tmp.set(
      (mx * 0.45 + Math.sin(t * 0.21) * 0.1 * live) * k,
      this.dist * 0.97 + lift * 0.12 + Math.sin(t * 0.17) * 0.06 * live * k,
      this.dist * 0.24 + this.lookShift + (my * 0.35 + Math.cos(t * 0.15) * 0.08 * live) * k
    );
    this.camSway.lerp(this.tmp, damp(2.2, dt));
    this.tmp.set((0.05 + mx * 0.12) * k, 0, this.lookShift + (my * 0.1) * k);
    this.look.lerp(this.tmp, damp(2.5, dt));
    // the travel itself is not lagged again: pos is already spring-smoothed, and a second lag would make
    // resting sheets swim against the floor
    this.camera.position.set(this.camSway.x + hx, this.camSway.y, this.camSway.z + off);
    this.lookAt.set(this.look.x + hx, this.look.y, this.look.z + off);
    this.camera.lookAt(this.lookAt);
    this.camera.rotation.z += Math.sin(t * 0.13) * 0.004 * live; // a hand-held hint of roll

    const moving = live > 0 && (Math.abs(this.vel) > 1e-3 || this.sheets.some((_s, i) => Math.abs(this.pos - i) > 0.15 && Math.abs(this.pos - i) < 0.78));
    this.renderer.shadowMap.needsUpdate = moving || this.pos !== this.lastPos;
    this.lastPos = this.pos;

    // adaptive resolution: if frames keep running long, render fewer pixels rather than drop frames
    if (rawDt > 1 / 40 && rawDt < 0.2) this.slow += rawDt;
    else this.slow = Math.max(0, this.slow - rawDt * 0.5);
    if (this.slow > 1 && this.dpr > 0.75) {
      this.dpr = Math.max(0.75, this.dpr - 0.25);
      this.renderer.setPixelRatio(this.dpr);
      this.resize();
      this.slow = 0;
    }

    this.renderer.render(this.scene, this.camera);
    this.frameMs = this.frameMs * 0.9 + (performance.now() - t0) * 0.1;
  };

  dispose() {
    cancelAnimationFrame(this.raf);
    this.ro.disconnect();
    this.observer.disconnect();
    for (const s of this.sheets) s.dispose(this.scene);
    this.textures.forEach((t) => t.dispose());
    this.scene.traverse((o) => {
      const m = o as THREE.Mesh;
      m.geometry?.dispose();
      const mat = m.material as THREE.Material | THREE.Material[] | undefined;
      if (Array.isArray(mat)) mat.forEach((x) => x.dispose());
      else mat?.dispose();
    });
    this.renderer.dispose();
    this.renderer.domElement.remove();
  }
}
