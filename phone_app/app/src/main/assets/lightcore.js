/* Light Camera's colour rules: camera thumbnail in, WiZ bulb command out.
 *
 * A JavaScript copy of wipro_lights/camera.py (CameraSync, Calibration) and
 * wipro_lights/extract.py, so the phone can do everything the PC did.
 * Pure code, no page or network: it runs in the app and in Node for testing.
 */
(function (root) {
  "use strict";

  const WIDTH = 64, HEIGHT = 36, PIXELS = WIDTH * HEIGHT, FRAME = PIXELS * 3;
  // Brightness (0-255) below which the bulb goes dark, and above which it comes
  // back. Two values so a very dark scene does not make it blink.
  const OFF_BELOW = 10, ON_ABOVE = 16;
  // Share of colourful pixels needed to leave white mode, and to return to it.
  const COLOUR_ABOVE = 0.06, WHITE_BELOW = 0.04;
  // All LEDs at zero: goes dark at once, unlike switching off, which fades.
  const OFF = { state: true, r: 0, g: 0, b: 0, c: 0, w: 0 };

  /* ------------------------------------------------------------ numbers */

  // Python's round(): halves go to the even neighbour.
  function pyRound(x) {
    const r = Math.round(x);
    return Math.abs(x % 1) === 0.5 && r % 2 !== 0 ? r - 1 : r;
  }

  function clamp(value, low = 0, high = 255) {
    return pyRound(Math.max(low, Math.min(high, pyRound(value))));
  }

  function toHex(rgb) {
    return "#" + rgb.map((c) => clamp(c).toString(16).padStart(2, "0")).join("");
  }

  // Perceptual-ish distance, roughly 0-100 (the "redmean" weighting).
  function distance(a, b) {
    const rmean = (a[0] + b[0]) / 2;
    const dr = a[0] - b[0], dg = a[1] - b[1], db = a[2] - b[2];
    const raw = Math.sqrt((2 + rmean / 256) * dr * dr + 4 * dg * dg + (2 + (255 - rmean) / 256) * db * db);
    return raw / 764.83 * 100;
  }

  // colorsys.rgb_to_hsv on 0-1 values: -> [hue 0-1, saturation, value].
  function hsv(r, g, b) {
    const maxc = Math.max(r, g, b), minc = Math.min(r, g, b);
    if (minc === maxc) return [0, 0, maxc];
    const span = maxc - minc;
    const s = span / maxc;
    const rc = (maxc - r) / span, gc = (maxc - g) / span, bc = (maxc - b) / span;
    let h;
    if (r === maxc) h = bc - gc;
    else if (g === maxc) h = 2 + rc - bc;
    else h = 4 + gc - rc;
    return [(((h / 6) % 1) + 1) % 1, s, maxc];
  }

  // (hue 0-360, saturation 0-1, value 0-1) -> RGB 0-255, as colour.hsv_to_rgb.
  function hsvToRgb(h, s, v) {
    h = (((h % 360) + 360) % 360) / 360;
    s = Math.max(0, Math.min(1, s));
    v = Math.max(0, Math.min(1, v));
    let r, g, b;
    if (s === 0) {
      r = g = b = v;
    } else {
      const i = Math.floor(h * 6), f = h * 6 - i;
      const p = v * (1 - s), q = v * (1 - s * f), t = v * (1 - s * (1 - f));
      [r, g, b] = [[v, t, p], [q, v, p], [p, v, t], [p, q, v], [t, p, v], [v, p, q]][i % 6];
    }
    return [clamp(r * 255), clamp(g * 255), clamp(b * 255)];
  }

  function boostSaturation(rgb, factor = 1.6, minValue = 0.35) {
    const [h, s, v] = hsv(rgb[0] / 255, rgb[1] / 255, rgb[2] / 255);
    return hsvToRgb(h * 360, Math.min(1, s * factor), Math.max(minValue, v));
  }

  /* ------------------------------------------------------------ colours */

  function extractAverage(frame) {
    const sum = [0, 0, 0];
    for (let i = 0; i < frame.length; i += 3) {
      sum[0] += frame[i]; sum[1] += frame[i + 1]; sum[2] += frame[i + 2];
    }
    const n = frame.length / 3;
    return sum.map((s) => clamp(s / n));
  }

  function extractBoosted(frame, boost = 1.8) {
    return boostSaturation(extractAverage(frame), boost);
  }

  // The most visually prominent hue: pixels bucketed by hue, weighted by
  // saturation squared times value, so a vivid patch beats a grey expanse.
  function extractDominant(frame, bins = 36, minSaturation = 0.12, minValue = 0.10) {
    const hues = [], sats = [], vals = [], idx = [], weights = [];
    const histogram = new Float64Array(bins);
    for (let i = 0; i < frame.length; i += 3) {
      const [h, s, v] = hsv(frame[i] / 255, frame[i + 1] / 255, frame[i + 2] / 255);
      if (s < minSaturation || v < minValue) continue;
      const bin = Math.min(Math.floor(h * bins), bins - 1);
      const w = s * s * v;
      hues.push(h); sats.push(s); vals.push(v); idx.push(bin); weights.push(w);
      histogram[bin] += w;
    }
    if (!hues.length) return extractBoosted(frame);
    let peak = 0, total = 0;
    for (let b = 0; b < bins; b++) {
      total += histogram[b];
      if (histogram[b] > histogram[peak]) peak = b;
    }
    if (total <= 0 || histogram[peak] / Math.max(frame.length / 3, 1) < 1e-4) return extractBoosted(frame);
    // Neighbouring bins too, so a hue on a bin edge is not split in two.
    const near = new Set([(peak - 1 + bins) % bins, peak, (peak + 1) % bins]);
    let sw = 0, sin = 0, cos = 0, sat = 0, val = 0;
    for (let k = 0; k < hues.length; k++) {
      if (!near.has(idx[k])) continue;
      const w = weights[k], angle = hues[k] * 2 * Math.PI;
      sw += w; sin += Math.sin(angle) * w; cos += Math.cos(angle) * w;
      sat += sats[k] * w; val += vals[k] * w;
    }
    if (sw <= 0) return extractBoosted(frame);
    // Hue is circular: averaged as angles, or reds either side of 0 make cyan.
    const meanHue = (((Math.atan2(sin, cos) / (2 * Math.PI)) % 1) + 1) % 1;
    return hsvToRgb(meanHue * 360, Math.min(1, (sat / sw) * 1.25), Math.max(0.45, val / sw));
  }

  /* -------------------------------------------------------- calibration */

  // sRGB 0-255 to linear light 0-1, where colour mixing is simple addition.
  const LINEAR = new Float64Array(256);
  for (let i = 0; i < 256; i++) {
    const v = i / 255;
    LINEAR[i] = v <= 0.04045 ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4);
  }

  function fromLinear(v) {
    v = Math.max(0, Math.min(1, v));
    const s = v <= 0.0031308 ? v * 12.92 : 1.055 * Math.pow(v, 1 / 2.4) - 0.055;
    return Math.max(0, Math.min(255, Math.floor(s * 255 + 0.5)));
  }

  function median(values) {
    const sorted = Float64Array.from(values).sort();
    const mid = sorted.length >> 1;
    return sorted.length % 2 ? sorted[mid] : (sorted[mid - 1] + sorted[mid]) / 2;
  }

  function det3(m) {
    return m[0][0] * (m[1][1] * m[2][2] - m[1][2] * m[2][1])
      - m[0][1] * (m[1][0] * m[2][2] - m[1][2] * m[2][0])
      + m[0][2] * (m[1][0] * m[2][1] - m[1][1] * m[2][0]);
  }

  function inverse3(m) {
    const d = det3(m);
    const c = (r1, c1, r2, c2) => m[r1][c1] * m[r2][c2] - m[r1][c2] * m[r2][c1];
    return [
      [c(1, 1, 2, 2) / d, -c(0, 1, 2, 2) / d, c(0, 1, 1, 2) / d],
      [-c(1, 0, 2, 2) / d, c(0, 0, 2, 2) / d, -c(0, 0, 1, 2) / d],
      [c(1, 0, 2, 1) / d, -c(0, 0, 2, 1) / d, c(0, 0, 1, 1) / d],
    ];
  }

  // Eigenvalues of a symmetric 3x3 matrix (closed form).
  function symmetricEigenvalues(a) {
    const p1 = a[0][1] ** 2 + a[0][2] ** 2 + a[1][2] ** 2;
    const q = (a[0][0] + a[1][1] + a[2][2]) / 3;
    if (p1 === 0) return [a[0][0], a[1][1], a[2][2]];
    const p2 = (a[0][0] - q) ** 2 + (a[1][1] - q) ** 2 + (a[2][2] - q) ** 2 + 2 * p1;
    const p = Math.sqrt(p2 / 6);
    const b = a.map((row, i) => row.map((v, j) => (v - (i === j ? q : 0)) / p));
    const r = det3(b) / 2;
    const phi = r <= -1 ? Math.PI / 3 : r >= 1 ? 0 : Math.acos(r) / 3;
    const e1 = q + 2 * p * Math.cos(phi);
    const e3 = q + 2 * p * Math.cos(phi + (2 * Math.PI) / 3);
    return [e1, 3 * q - e1 - e3, e3];
  }

  // 2-norm condition number, as numpy.linalg.cond.
  function condition(m) {
    const ata = [0, 1, 2].map((i) => [0, 1, 2].map((j) => m[0][i] * m[0][j] + m[1][i] * m[1][j] + m[2][i] * m[2][j]));
    const e = symmetricEigenvalues(ata);
    const low = Math.min(...e);
    return low <= 0 ? Infinity : Math.sqrt(Math.max(...e) / low);
  }

  // Undoes what the camera does to a screen's colours.
  class Calibration {
    constructor(black = null, matrix = null) {
      this.black = black;
      this.matrix = matrix;
    }

    apply(frame) {
      if (!this.matrix) return frame;
      const [b0, b1, b2] = this.black, m = this.matrix;
      const out = new Uint8Array(frame.length);
      for (let i = 0; i < frame.length; i += 3) {
        const r = LINEAR[frame[i]] - b0, g = LINEAR[frame[i + 1]] - b1, b = LINEAR[frame[i + 2]] - b2;
        out[i] = fromLinear(m[0][0] * r + m[0][1] * g + m[0][2] * b);
        out[i + 1] = fromLinear(m[1][0] * r + m[1][1] * g + m[1][2] * b);
        out[i + 2] = fromLinear(m[2][0] * r + m[2][1] * g + m[2][2] * b);
      }
      return out;
    }

    // From pictures of black, white and optionally red, green, blue.
    // Returns [calibration, "full" or "basic"]; throws when they cannot be right.
    static measure(frames) {
      const seen = frames.map((f) => [0, 1, 2].map((c) => {
        const values = new Float64Array(f.length / 3);
        for (let i = 0; i < values.length; i++) values[i] = LINEAR[f[i * 3 + c]];
        return median(values);
      }));
      const black = seen[0], white = seen[1];
      const span = [0, 1, 2].map((i) => white[i] - black[i]);
      if (Math.min(...span) < 0.04) {
        throw new Error("White and black look too alike. Check the box is on the screen " +
          "and the room is not too bright.");
      }
      if (seen.length === 5) {
        // Column n is what the camera sees when the screen shows primary n.
        const mix = [0, 1, 2].map((row) => [0, 1, 2].map((col) => seen[2 + col][row] - black[row]));
        const strongestIsOwn = [0, 1, 2].every((n) => {
          const column = [mix[0][n], mix[1][n], mix[2][n]];
          return column.indexOf(Math.max(...column)) === n;
        });
        if (strongestIsOwn && condition(mix) < 15) {
          const inverse = inverse3(mix);
          const whiteReads = inverse.map((row) => row[0] * span[0] + row[1] * span[1] + row[2] * span[2]);
          if (Math.min(...whiteReads) > 0.2) {
            // Scaled so the screen's white comes out exactly white.
            return [new Calibration(black, inverse.map((row, i) => row.map((v) => v / whiteReads[i]))), "full"];
          }
        }
      }
      return [new Calibration(black, [[1 / span[0], 0, 0], [0, 1 / span[1], 0], [0, 0, 1 / span[2]]]), "basic"];
    }

    toJSON() {
      return { black: this.black, matrix: this.matrix };
    }

    static fromJSON(data) {
      const ok = data && Array.isArray(data.black) && data.black.length === 3 &&
        Array.isArray(data.matrix) && data.matrix.length === 3;
      return ok ? new Calibration(data.black, data.matrix) : new Calibration();
    }
  }

  /* --------------------------------------------------------------- bulb */

  // WiZ separates hue from brightness: the colour at full strength, and how
  // dark it is as "dimming" (10-100).
  function rgbParams(rgb) {
    let [r, g, b] = rgb.map((c) => clamp(c));
    const peak = Math.max(r, g, b);
    if (peak) [r, g, b] = [r, g, b].map((c) => pyRound((c * 255) / peak));
    else r = g = b = 255;
    return { state: true, r, g, b, dimming: clamp((peak / 255) * 100, 10, 100) };
  }

  function whiteParams(temp, dimming) {
    return { state: true, temp: clamp(temp, 2200, 6500), dimming: clamp(dimming, 10, 100) };
  }

  // setPilot parameters that bring back a state read with getPilot.
  function pilotParams(was) {
    const params = { state: was.state === undefined ? true : was.state };
    if (was.sceneId) params.sceneId = was.sceneId;
    else if (was.temp) params.temp = was.temp;
    else for (const k of ["r", "g", "b", "c", "w"]) if (k in was) params[k] = was[k];
    if ("dimming" in was) params.dimming = was.dimming;
    return params;
  }

  // WiZ model names say what the LEDs can do: SHRGB colour, SHTW and SHDW white.
  function kind(module) {
    return String(module).toUpperCase().includes("RGB") ? "colour" : "white only";
  }

  /* --------------------------------------------------------------- sync */

  // Turns camera thumbnails into bulb commands, at most one per minInterval.
  class Sync {
    constructor({ send = () => {}, active = () => true, minInterval = 0.5,
                  clock = () => performance.now() / 1000 } = {}) {
      this.send = send;
      this.active = active;
      this.minInterval = minInterval;
      this.clock = clock;
      this.calibration = new Calibration();
      this.pausedUntil = 0;
      this.reset();
      this.colourful = false;
      this.off = false;
      // A bulb without colour LEDs gets the nearest white instead.
      this.whiteOnly = false;
    }

    // Forget what was sent, e.g. after changing bulb, so the next picture goes out.
    reset() {
      this.smoothed = null;
      this.lastSent = null;
      this.lastTime = -Infinity;
    }

    // Pause and darken the bulb so its light does not reach the screen.
    startCalibration(seconds = 600) {
      this.pausedUntil = this.clock() + seconds;
      if (this.active()) this.send(OFF);
    }

    endCalibration() {
      this.pausedUntil = 0;
      this.reset();
    }

    // Send nothing for a while (0 to carry on), e.g. while the bulb blinks.
    hold(seconds) {
      this.pausedUntil = seconds ? this.clock() + seconds : 0;
      this.lastSent = null;
    }

    // -> [dominant colour at the picture's brightness, that brightness]
    analyse(frame) {
      const corrected = this.calibration.apply(frame);
      let colourfulPixels = 0, peakTotal = 0;
      for (let i = 0; i < corrected.length; i += 3) {
        const r = corrected[i], g = corrected[i + 1], b = corrected[i + 2];
        const peak = Math.max(r, g, b);
        const saturation = (peak - Math.min(r, g, b)) / Math.max(peak, 1);
        if (saturation > 0.3 && peak > 40) colourfulPixels++;
        peakTotal += peak;
      }
      const pixels = corrected.length / 3;
      // A camera tints white and grey a little. Only look for a dominant hue
      // when a real share of the picture is actually colourful.
      this.colourful = colourfulPixels / pixels > (this.colourful ? WHITE_BELOW : COLOUR_ABOVE);
      const colour = this.colourful ? extractDominant(corrected, 36, 0.3, 0.15) : extractAverage(corrected);
      const level = peakTotal / pixels;
      const scale = level / Math.max(Math.max(...colour), 1);
      return [colour.map((c) => clamp(c * scale)), level];
    }

    // One picture. Returns the colour shown, or null while paused.
    handle(frame) {
      if (this.clock() < this.pausedUntil) return null;
      const [colour, level] = this.analyse(frame);
      const previous = this.smoothed;
      // Jump straight to a real change; only smooth out camera flicker.
      if (previous === null || distance(colour, previous) > 8) this.smoothed = colour.slice();
      else this.smoothed = colour.map((c, i) => 0.4 * c + 0.6 * previous[i]);
      const [r, g, b] = this.smoothed.map((c) => pyRound(c));

      this.off = level < (this.off ? ON_ABOVE : OFF_BELOW);
      if (this.off) {
        this._send(["off"]);
        return [0, 0, 0];
      }
      if (this.colourful && !this.whiteOnly) {
        this._send(["rgb", r, g, b]);
      } else {
        const peak = Math.max(r, g, b, 1);
        // Redder greys get a warmer white, bluer ones a cooler white.
        const temp = clamp(6000 - ((r - b) / peak) * 12000, 2700, 6500);
        this._send(["white", temp, clamp((peak / 255) * 100, 10, 100)]);
      }
      return [r, g, b];
    }

    _differs(command) {
      const last = this.lastSent;
      if (!last || last[0] !== command[0]) return true;
      if (command[0] === "rgb") return distance(command.slice(1), last.slice(1)) >= 1;
      if (command[0] === "white") return Math.abs(command[1] - last[1]) >= 150 || Math.abs(command[2] - last[2]) >= 2;
      return false;
    }

    _send(command) {
      if (!this.active()) return;
      const now = this.clock();
      // Also resend now and then, because UDP packets can be lost.
      const stale = now - this.lastTime > 2;
      if (!stale && (!this._differs(command) || now - this.lastTime < this.minInterval)) return;
      if (command[0] === "off") this.send(OFF);
      else if (command[0] === "white") this.send(whiteParams(command[1], command[2]));
      else this.send(rgbParams(command.slice(1)));
      this.lastSent = command;
      this.lastTime = now;
    }
  }

  const api = {
    WIDTH, HEIGHT, FRAME, OFF, Calibration, Sync, clamp, distance, toHex, hsvToRgb,
    extractAverage, extractDominant, rgbParams, whiteParams, pilotParams, kind,
  };
  if (typeof module === "object" && module.exports) module.exports = api;
  else root.LightCore = api;
})(this);
