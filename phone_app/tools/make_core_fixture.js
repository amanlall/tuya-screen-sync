// Records what lightcore.js (the tested web version) does with a set of
// pictures, so the Android copy (Core.java) can be checked against it:
//   node phone_app/tools/make_core_fixture.js
// writes phone_app/app/src/test/resources/core_fixture.json.
// Pictures are described as recipes that CoreTest.java draws the same way.
"use strict";
const fs = require("fs");
const path = require("path");
const core = require("../app/src/main/assets/lightcore.js");

const W = 64, H = 36;

function draw(recipe) {
  const f = new Uint8Array(W * H * 3);
  for (let y = 0; y < H; y++) {
    for (let x = 0; x < W; x++) {
      const c = pixel(recipe, x, y);
      f.set(c, (y * W + x) * 3);
    }
  }
  return f;
}

// Integer arithmetic only, so Java draws exactly the same picture.
function pixel(r, x, y) {
  switch (r.type) {
    case "solid": return r.a;
    case "split": return x < r.at ? r.a : r.b;
    case "gradient":
      return [0, 1, 2].map((i) => Math.floor((r.a[i] * (W - 1 - x) + r.b[i] * x) / (W - 1)));
    case "box": return x >= r.x0 && x < r.x1 && y >= r.y0 && y < r.y1 ? r.b : r.a;
    case "bars": return r.colours[Math.floor((x * r.colours.length) / W)];
    default: throw new Error(r.type);
  }
}

const recipes = [
  { type: "solid", a: [0, 0, 0] },
  { type: "solid", a: [255, 255, 255] },
  { type: "solid", a: [128, 128, 128] },
  { type: "solid", a: [12, 12, 12] },
  { type: "solid", a: [20, 20, 20] },
  { type: "solid", a: [255, 0, 0] },
  { type: "solid", a: [0, 200, 0] },
  { type: "solid", a: [20, 40, 230] },
  { type: "solid", a: [250, 180, 40] },
  { type: "solid", a: [200, 190, 170] },
  { type: "solid", a: [160, 170, 200] },
  { type: "solid", a: [90, 20, 120] },
  { type: "split", a: [0, 0, 0], b: [255, 60, 0], at: 40 },
  { type: "split", a: [240, 240, 240], b: [0, 90, 255], at: 60 },
  { type: "split", a: [255, 0, 0], b: [0, 0, 255], at: 32 },
  { type: "gradient", a: [0, 0, 0], b: [255, 255, 255] },
  { type: "gradient", a: [255, 0, 0], b: [0, 0, 255] },
  { type: "gradient", a: [30, 200, 60], b: [200, 30, 160] },
  { type: "box", a: [10, 10, 10], b: [0, 220, 220], x0: 20, y0: 10, x1: 44, y1: 26 },
  { type: "box", a: [230, 230, 220], b: [180, 0, 40], x0: 0, y0: 0, x1: 10, y1: 36 },
  { type: "bars", colours: [[255, 0, 0], [0, 255, 0], [0, 0, 255], [255, 255, 0]] },
  { type: "bars", colours: [[40, 40, 40], [200, 100, 0], [40, 40, 40]] },
];

const frames = recipes.map(draw);
const calibration = new core.Calibration(
  [0.01, 0.012, 0.015],
  [[1.1, -0.05, 0.0], [-0.03, 1.05, 0.0], [0.0, -0.02, 1.2]],
);

const extract = frames.map((f) => ({
  average: core.extractAverage(f),
  dominant: core.extractDominant(f, 36, 0.3, 0.15),
  calibrated: Array.from(calibration.apply(f).slice(0, 9)),
}));

// A run of pictures through Sync with a pretend clock, recording every command.
function run(options) {
  let now = 0;
  const sent = [];
  const sync = new core.Sync({ send: (p) => sent.push({ at: now, params: p }), clock: () => now, minInterval: 0.5 });
  if (options.whiteOnly) sync.whiteOnly = true;
  if (options.calibrated) sync.calibration = calibration;
  const shown = [];
  for (const step of options.steps) {
    now = Math.round((now + step.after) * 1000) / 1000;
    if (step.hold !== undefined) { sync.hold(step.hold); continue; }
    const out = sync.handle(frames[step.frame]);
    shown.push(out ? Array.from(out) : null);
  }
  return { options: { whiteOnly: !!options.whiteOnly, calibrated: !!options.calibrated }, steps: options.steps, shown, sent };
}

const steps = [];
const order = [5, 5, 5, 6, 6, 0, 0, 0, 3, 4, 4, 1, 2, 9, 10, 12, 13, 14, 16, 17, 18, 19, 20, 21, 7, 8, 11, 15];
for (const frame of order) {
  for (let k = 0; k < 4; k++) steps.push({ frame, after: 0.1 });
}
steps.push({ hold: 1, after: 0.1 });
for (let k = 0; k < 15; k++) steps.push({ frame: 8, after: 0.1 });
// A long still spell: resends after 2 seconds.
for (let k = 0; k < 10; k++) steps.push({ frame: 8, after: 0.7 });

const runs = [run({ steps }), run({ steps, whiteOnly: true }), run({ steps, calibrated: true })];

const params = [
  { rgb: [255, 0, 0], out: core.rgbParams([255, 0, 0]) },
  { rgb: [0, 0, 0], out: core.rgbParams([0, 0, 0]) },
  { rgb: [100, 50, 25], out: core.rgbParams([100, 50, 25]) },
  { rgb: [3, 2, 1], out: core.rgbParams([3, 2, 1]) },
  { white: [2000, 5], out: core.whiteParams(2000, 5) },
  { white: [4321.5, 55.5], out: core.whiteParams(4321.5, 55.5) },
];

const out = path.join(__dirname, "../app/src/test/resources/core_fixture.json");
fs.mkdirSync(path.dirname(out), { recursive: true });
fs.writeFileSync(out, JSON.stringify({
  recipes, calibration: calibration.toJSON(), extract, runs, params,
}));
console.log("wrote", out, fs.statSync(out).size, "bytes;", runs.map((r) => r.sent.length + " sends").join(", "));
