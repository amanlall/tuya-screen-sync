package com.lightcamera.app;

/**
 * Light Camera's colour rules: a thumbnail in, a WiZ bulb command out.
 *
 * A line-for-line Java copy of assets/lightcore.js (itself a copy of the PC
 * version), so pictures can be handled while the app's screen is off. Plain
 * Java with no Android parts, so CoreTest can check it against the JavaScript.
 * Pictures are int arrays of R, G, B values 0-255.
 */
final class Core {
    private Core() {}

    // Brightness (0-255) below which the bulb goes dark, and above which it
    // comes back. Two values so a very dark scene does not make it blink.
    static final int OFF_BELOW = 10, ON_ABOVE = 16;
    // Share of colourful pixels needed to leave white mode, and to return to it.
    static final double COLOUR_ABOVE = 0.06, WHITE_BELOW = 0.04;
    /** A colour change this big (0-441) skips the twice-a-second limit. */
    static final double BIG_JUMP = 60;
    // All LEDs at zero: goes dark at once, unlike switching off, which fades.
    static final String OFF = "{\"state\":true,\"r\":0,\"g\":0,\"b\":0,\"c\":0,\"w\":0}";

    /* ------------------------------------------------------------ numbers */

    /** Python's round(): halves go to the even neighbour. */
    static int round(double x) {
        return (int) Math.rint(x);
    }

    static int clamp(double value) {
        return clamp(value, 0, 255);
    }

    static int clamp(double value, double low, double high) {
        return round(Math.max(low, Math.min(high, round(value))));
    }

    static String hex(int[] rgb) {
        return String.format("#%02x%02x%02x", clamp(rgb[0]), clamp(rgb[1]), clamp(rgb[2]));
    }

    /** Perceptual-ish distance, roughly 0-100 (the "redmean" weighting). */
    static double distance(double r1, double g1, double b1, double r2, double g2, double b2) {
        double rmean = (r1 + r2) / 2;
        double dr = r1 - r2, dg = g1 - g2, db = b1 - b2;
        double raw = Math.sqrt((2 + rmean / 256) * dr * dr + 4 * dg * dg + (2 + (255 - rmean) / 256) * db * db);
        return raw / 764.83 * 100;
    }

    static double distance(int[] a, int[] b) {
        return distance(a[0], a[1], a[2], b[0], b[1], b[2]);
    }

    /** RGB 0-1 to {hue 0-1, saturation, value}, as Python's colorsys. */
    static double[] hsv(double r, double g, double b) {
        double maxc = Math.max(r, Math.max(g, b)), minc = Math.min(r, Math.min(g, b));
        if (minc == maxc) return new double[] {0, 0, maxc};
        double span = maxc - minc;
        double s = span / maxc;
        double rc = (maxc - r) / span, gc = (maxc - g) / span, bc = (maxc - b) / span;
        double h;
        if (r == maxc) h = bc - gc;
        else if (g == maxc) h = 2 + rc - bc;
        else h = 4 + gc - rc;
        return new double[] {(((h / 6) % 1) + 1) % 1, s, maxc};
    }

    /** Hue 0-360, saturation and value 0-1, to RGB 0-255. */
    static int[] hsvToRgb(double h, double s, double v) {
        h = (((h % 360) + 360) % 360) / 360;
        s = Math.max(0, Math.min(1, s));
        v = Math.max(0, Math.min(1, v));
        double r, g, b;
        if (s == 0) {
            r = g = b = v;
        } else {
            int i = (int) Math.floor(h * 6);
            double f = h * 6 - i;
            double p = v * (1 - s), q = v * (1 - s * f), t = v * (1 - s * (1 - f));
            switch (i % 6) {
                case 0: r = v; g = t; b = p; break;
                case 1: r = q; g = v; b = p; break;
                case 2: r = p; g = v; b = t; break;
                case 3: r = p; g = q; b = v; break;
                case 4: r = t; g = p; b = v; break;
                default: r = v; g = p; b = q; break;
            }
        }
        return new int[] {clamp(r * 255), clamp(g * 255), clamp(b * 255)};
    }

    static int[] boostSaturation(int[] rgb, double factor, double minValue) {
        double[] hsv = hsv(rgb[0] / 255.0, rgb[1] / 255.0, rgb[2] / 255.0);
        return hsvToRgb(hsv[0] * 360, Math.min(1, hsv[1] * factor), Math.max(minValue, hsv[2]));
    }

    /* ------------------------------------------------------------ colours */

    static int[] extractAverage(int[] frame) {
        double r = 0, g = 0, b = 0;
        for (int i = 0; i < frame.length; i += 3) {
            r += frame[i];
            g += frame[i + 1];
            b += frame[i + 2];
        }
        double n = frame.length / 3;
        return new int[] {clamp(r / n), clamp(g / n), clamp(b / n)};
    }

    static int[] extractBoosted(int[] frame) {
        return boostSaturation(extractAverage(frame), 1.8, 0.35);
    }

    /**
     * The most visually prominent hue: pixels bucketed by hue, weighted by
     * saturation squared times value, so a vivid patch beats a grey expanse.
     */
    static int[] extractDominant(int[] frame, int bins, double minSaturation, double minValue) {
        int pixels = frame.length / 3;
        double[] hues = new double[pixels], sats = new double[pixels], vals = new double[pixels], weights = new double[pixels];
        int[] idx = new int[pixels];
        double[] histogram = new double[bins];
        int count = 0;
        for (int i = 0; i < frame.length; i += 3) {
            double[] hsv = hsv(frame[i] / 255.0, frame[i + 1] / 255.0, frame[i + 2] / 255.0);
            if (hsv[1] < minSaturation || hsv[2] < minValue) continue;
            int bin = Math.min((int) Math.floor(hsv[0] * bins), bins - 1);
            double w = hsv[1] * hsv[1] * hsv[2];
            hues[count] = hsv[0];
            sats[count] = hsv[1];
            vals[count] = hsv[2];
            idx[count] = bin;
            weights[count] = w;
            count++;
            histogram[bin] += w;
        }
        if (count == 0) return extractBoosted(frame);
        int peak = 0;
        double total = 0;
        for (int b = 0; b < bins; b++) {
            total += histogram[b];
            if (histogram[b] > histogram[peak]) peak = b;
        }
        if (total <= 0 || histogram[peak] / Math.max(frame.length / 3.0, 1) < 1e-4) return extractBoosted(frame);
        // Neighbouring bins too, so a hue on a bin edge is not split in two.
        int before = (peak - 1 + bins) % bins, after = (peak + 1) % bins;
        double sw = 0, sin = 0, cos = 0, sat = 0, val = 0;
        for (int k = 0; k < count; k++) {
            if (idx[k] != before && idx[k] != peak && idx[k] != after) continue;
            double w = weights[k], angle = hues[k] * 2 * Math.PI;
            sw += w;
            sin += Math.sin(angle) * w;
            cos += Math.cos(angle) * w;
            sat += sats[k] * w;
            val += vals[k] * w;
        }
        if (sw <= 0) return extractBoosted(frame);
        // Hue is circular: averaged as angles, or reds either side of 0 make cyan.
        double meanHue = (((Math.atan2(sin, cos) / (2 * Math.PI)) % 1) + 1) % 1;
        return hsvToRgb(meanHue * 360, Math.min(1, (sat / sw) * 1.25), Math.max(0.45, val / sw));
    }

    /* -------------------------------------------------------- calibration */

    // sRGB 0-255 to linear light 0-1, where colour mixing is simple addition.
    private static final double[] LINEAR = new double[256];

    static {
        for (int i = 0; i < 256; i++) {
            double v = i / 255.0;
            LINEAR[i] = v <= 0.04045 ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4);
        }
    }

    static int fromLinear(double v) {
        v = Math.max(0, Math.min(1, v));
        double s = v <= 0.0031308 ? v * 12.92 : 1.055 * Math.pow(v, 1 / 2.4) - 0.055;
        return (int) Math.max(0, Math.min(255, Math.floor(s * 255 + 0.5)));
    }

    /** Undoes what the camera does to a screen's colours (measured by the app's page). */
    static final class Calibration {
        final double[] black;
        final double[][] matrix;

        Calibration(double[] black, double[][] matrix) {
            this.black = black;
            this.matrix = matrix;
        }

        int[] apply(int[] frame) {
            if (matrix == null) return frame;
            double[][] m = matrix;
            int[] out = new int[frame.length];
            for (int i = 0; i < frame.length; i += 3) {
                double r = LINEAR[frame[i]] - black[0], g = LINEAR[frame[i + 1]] - black[1], b = LINEAR[frame[i + 2]] - black[2];
                out[i] = fromLinear(m[0][0] * r + m[0][1] * g + m[0][2] * b);
                out[i + 1] = fromLinear(m[1][0] * r + m[1][1] * g + m[1][2] * b);
                out[i + 2] = fromLinear(m[2][0] * r + m[2][1] * g + m[2][2] * b);
            }
            return out;
        }
    }

    /* --------------------------------------------------------------- bulb */

    /** WiZ: the colour at full strength, and how dark it is as "dimming" (10-100). */
    static String rgbParams(int r, int g, int b) {
        r = clamp(r);
        g = clamp(g);
        b = clamp(b);
        int peak = Math.max(r, Math.max(g, b));
        if (peak > 0) {
            r = round(r * 255.0 / peak);
            g = round(g * 255.0 / peak);
            b = round(b * 255.0 / peak);
        } else {
            r = g = b = 255;
        }
        return "{\"state\":true,\"r\":" + r + ",\"g\":" + g + ",\"b\":" + b
                + ",\"dimming\":" + clamp(peak / 255.0 * 100, 10, 100) + "}";
    }

    static String whiteParams(double temp, double dimming) {
        return "{\"state\":true,\"temp\":" + clamp(temp, 2200, 6500)
                + ",\"dimming\":" + clamp(dimming, 10, 100) + "}";
    }

    /* --------------------------------------------------------------- sync */

    interface Sender { void send(String params); }

    interface Active { boolean now(); }

    interface Clock { double seconds(); }

    static final class Analysis {
        final int[] colour;
        final double level;

        Analysis(int[] colour, double level) {
            this.colour = colour;
            this.level = level;
        }
    }

    /**
     * How the bulb follows a new colour. Instant jumps; the others fade there
     * over about {@code fade} seconds, updating the bulb at most every
     * {@code step} seconds while the fade is visible. Going dark is always
     * instant.
     */
    enum Feel {
        INSTANT(0, 0), FAST(0.25, 0.1), SMOOTH(1.0, 0.2), AMBIENT(4.0, 0.5);

        final double fade, step;

        Feel(double fade, double step) {
            this.fade = fade;
            this.step = step;
        }

        static Feel of(String name) {
            for (Feel f : values()) if (f.name().equalsIgnoreCase(name)) return f;
            return INSTANT;
        }
    }

    /** The look: as seen, richer colours, or softer and warmer for a dark room. */
    enum Style {
        NATURAL, VIVID, CINEMA;

        static Style of(String name) {
            for (Style s : values()) if (s.name().equalsIgnoreCase(name)) return s;
            return NATURAL;
        }
    }

    /** Never more than 10 commands a second, whatever the mode: WiZ bulbs drop more. */
    static final double FASTEST = 0.1;
    // Cinema keeps the bulb at this share of the brightness, and this much warmer.
    static final double CINEMA_LEVEL = 0.55;
    static final int CINEMA_WARMER = 1000;

    /**
     * Colour matches made by eye. Each match says: this colour on the screen
     * (or, for the camera, this colour as the camera saw it) should come out of
     * the bulb as this one. A colour in between is bent by the nearest matches,
     * weighted by inverse distance, so a saved colour comes out exactly as set.
     * Pure red, green and blue are pinned, and greys are never touched.
     */
    static final class Tuning {
        /** Brightness counts for this much, against hue and richness, when measuring nearness. */
        private static final double BRIGHTNESS_WEIGHT = 0.5;
        /** Below GREY_BELOW richness a colour is left alone; the change fades in to GREY_ABOVE. */
        private static final double GREY_BELOW = 0.10, GREY_ABOVE = 0.20;
        private static final double MAX_RATIO = 4;

        /** One match. seen is null when the camera has not measured it. */
        static final class Match {
            final int[] key, seen, bulb;

            Match(int[] key, int[] seen, int[] bulb) {
                this.key = key;
                this.seen = seen;
                this.bulb = bulb;
            }
        }

        private final Match[] matches;
        private final boolean active;

        /** With no user matches nothing changes; the pinned primaries only matter alongside some. */
        Tuning(Match[] userMatches) {
            active = userMatches.length > 0;
            matches = new Match[userMatches.length + 3];
            System.arraycopy(userMatches, 0, matches, 0, userMatches.length);
            int[][] primaries = {{255, 0, 0}, {0, 255, 0}, {0, 0, 255}};
            for (int i = 0; i < primaries.length; i++) {
                matches[userMatches.length + i] = new Match(primaries[i], null, primaries[i]);
            }
        }

        /**
         * The colour to send for an on-screen colour, or with bySeen the colour
         * the camera measured. Returns rgb itself when there are no matches.
         */
        int[] apply(int[] rgb, boolean bySeen) {
            if (!active) return rgb;
            double[] hsv = hsv(rgb[0] / 255.0, rgb[1] / 255.0, rgb[2] / 255.0);
            double h = hsv[0] * 360, s = hsv[1], v = hsv[2];
            double[] at = point(h, s, v);
            double weights = 0, hueShift = 0, richer = 0, brighter = 0;
            for (Match m : matches) {
                int[] source = bySeen && m.seen != null ? m.seen : m.key;
                double[] from = hsv(source[0] / 255.0, source[1] / 255.0, source[2] / 255.0);
                double[] p = point(from[0] * 360, from[1], from[2]);
                double d2 = sq(at[0] - p[0]) + sq(at[1] - p[1]) + sq(at[2] - p[2]);
                if (d2 < 1e-12) return m.bulb.clone();
                double[] to = hsv(m.bulb[0] / 255.0, m.bulb[1] / 255.0, m.bulb[2] / 255.0);
                // Hue has no meaning for a grey, so a grey on either side moves no hue.
                boolean grey = from[1] < GREY_BELOW || to[1] < GREY_BELOW;
                double w = 1 / d2;
                weights += w;
                hueShift += w * (grey ? 0 : wrap(to[0] * 360 - from[0] * 360));
                richer += w * bound(to[1] / Math.max(from[1], 0.05), MAX_RATIO);
                brighter += w * bound(to[2] / Math.max(from[2], 0.05), MAX_RATIO);
            }
            int[] tuned = hsvToRgb(h + hueShift / weights, clamp01(s * richer / weights),
                    clamp01(v * brighter / weights));
            // Greys and near-greys stay as they are, fading in above GREY_BELOW.
            double amount = clamp01((s - GREY_BELOW) / (GREY_ABOVE - GREY_BELOW));
            int[] result = new int[3];
            for (int i = 0; i < 3; i++) {
                result[i] = round(rgb[i] + (tuned[i] - rgb[i]) * amount);
            }
            return result;
        }

        /** Hue in degrees, richness and brightness as a point on a plane, so hue wraps round. */
        private static double[] point(double hueDegrees, double s, double v) {
            double a = Math.toRadians(hueDegrees);
            return new double[] {s * Math.cos(a), s * Math.sin(a), v * BRIGHTNESS_WEIGHT};
        }

        /** Degrees into -180 to 180. */
        private static double wrap(double degrees) {
            return ((degrees % 360) + 540) % 360 - 180;
        }

        private static double sq(double x) {
            return x * x;
        }

        private static double clamp01(double x) {
            return Math.max(0, Math.min(1, x));
        }

        /** Keeps a ratio between 0 and limit. */
        private static double bound(double x, double limit) {
            return Math.max(0, Math.min(limit, x));
        }
    }

    /** Turns thumbnails into bulb commands, at most one per minInterval seconds. */
    static final class Sync {
        private static final int OFF_COMMAND = 0, RGB = 1, WHITE = 2;

        private final Sender sender;
        private final Active active;
        private final double minInterval, quickInterval;
        private final Clock clock;
        Calibration calibration = new Calibration(null, null);
        boolean colourful, off;
        /** A bulb without colour LEDs gets the nearest white instead. */
        boolean whiteOnly;
        Feel feel = Feel.INSTANT;
        Style style = Style.NATURAL;
        /** Colour matches, or null for none. */
        Tuning tuning;
        /** Match on what the camera saw (camera mode), not the colour on the screen. */
        boolean tuneBySeen;
        private double pausedUntil;
        private double[] smoothed;
        // The last colour measured, kept even while paused, so the matching screen can read it.
        private int[] measured;
        // A fade in progress: where it is heading, where it is now, and when.
        private int[] target;
        private double[] faded;
        private double fadedAt;
        private int[] lastSent;
        private double lastTime = Double.NEGATIVE_INFINITY;

        Sync(Sender sender, Active active, double minInterval, Clock clock) {
            this(sender, active, minInterval, minInterval, clock);
        }

        /**
         * Small changes go out at most every minInterval seconds; a big one
         * (a scene cut, going dark, colour to white) after only quickInterval,
         * so the bulb is not half a second behind a cut.
         */
        Sync(Sender sender, Active active, double minInterval, double quickInterval, Clock clock) {
            this.sender = sender;
            this.active = active;
            this.minInterval = minInterval;
            this.quickInterval = Math.min(quickInterval, minInterval);
            this.clock = clock;
        }

        /** Forget what was sent, e.g. after changing bulb, so the next picture goes out. */
        void reset() {
            smoothed = null;
            target = null;
            faded = null;
            lastSent = null;
            lastTime = Double.NEGATIVE_INFINITY;
        }

        /** Pause and darken the bulb so its light does not reach the screen. */
        void startCalibration(double seconds) {
            pausedUntil = clock.seconds() + seconds;
            if (active.now()) sender.send(OFF);
        }

        void endCalibration() {
            pausedUntil = 0;
            reset();
        }

        /** Send nothing for a while (0 to carry on), e.g. while the bulb blinks. */
        void hold(double seconds) {
            pausedUntil = seconds > 0 ? clock.seconds() + seconds : 0;
            lastSent = null;
            faded = null;
        }

        Analysis analyse(int[] frame) {
            int[] corrected = calibration.apply(frame);
            int colourfulPixels = 0;
            double peakTotal = 0;
            for (int i = 0; i < corrected.length; i += 3) {
                int r = corrected[i], g = corrected[i + 1], b = corrected[i + 2];
                int peak = Math.max(r, Math.max(g, b));
                double saturation = (peak - Math.min(r, Math.min(g, b))) / (double) Math.max(peak, 1);
                if (saturation > 0.3 && peak > 40) colourfulPixels++;
                peakTotal += peak;
            }
            double pixels = corrected.length / 3;
            // A camera tints white and grey a little. Only look for a dominant
            // hue when a real share of the picture is actually colourful.
            colourful = colourfulPixels / pixels > (colourful ? WHITE_BELOW : COLOUR_ABOVE);
            int[] colour = colourful ? extractDominant(corrected, 36, 0.3, 0.15) : extractAverage(corrected);
            double level = peakTotal / pixels;
            double scale = level / Math.max(Math.max(colour[0], Math.max(colour[1], colour[2])), 1);
            return new Analysis(new int[] {clamp(colour[0] * scale), clamp(colour[1] * scale), clamp(colour[2] * scale)}, level);
        }

        /** The last colour the camera measured, even while paused, or null. */
        int[] measured() {
            return measured == null ? null : measured.clone();
        }

        /** One picture. Returns the colour shown, or null while paused. */
        int[] handle(int[] frame) {
            Analysis analysis = analyse(frame);
            int[] colour = analysis.colour;
            measured = colour.clone();
            if (clock.seconds() < pausedUntil) return null;
            double[] previous = smoothed;
            // Jump straight to a real change; only smooth out camera flicker.
            if (previous == null || distance(colour[0], colour[1], colour[2], previous[0], previous[1], previous[2]) > 8) {
                smoothed = new double[] {colour[0], colour[1], colour[2]};
            } else {
                smoothed = new double[] {
                    0.4 * colour[0] + 0.6 * previous[0],
                    0.4 * colour[1] + 0.6 * previous[1],
                    0.4 * colour[2] + 0.6 * previous[2],
                };
            }
            int r = round(smoothed[0]), g = round(smoothed[1]), b = round(smoothed[2]);

            off = analysis.level < (off ? ON_ABOVE : OFF_BELOW);
            if (off) {
                deliver(new int[] {OFF_COMMAND}, true);
                return new int[] {0, 0, 0};
            }
            if (colourful && !whiteOnly) {
                int[] tuned = tune(new int[] {r, g, b}, tuneBySeen);
                deliver(new int[] {RGB, tuned[0], tuned[1], tuned[2]}, true);
                return tuned;
            }
            int peak = Math.max(Math.max(r, g), Math.max(b, 1));
            // Redder greys get a warmer white, bluer ones a cooler white.
            int temp = clamp(6000 - ((double) (r - b) / peak) * 12000, 2700, 6500);
            deliver(new int[] {WHITE, temp, clamp(peak / 255.0 * 100, 10, 100)}, true);
            return new int[] {r, g, b};
        }

        /** The colour after any matches made by eye. */
        private int[] tune(int[] rgb, boolean bySeen) {
            return tuning == null ? rgb : tuning.apply(rgb, bySeen);
        }

        /** A colour worked out elsewhere (music mode), under the same limits. */
        void show(int[] rgb) {
            if (clock.seconds() < pausedUntil) return;
            int r = clamp(rgb[0]), g = clamp(rgb[1]), b = clamp(rgb[2]);
            // Never the quick way: music would flash on every drum hit.
            if (!whiteOnly) {
                // Music always matches on the screen colour, never on what a camera saw.
                int[] tuned = tune(new int[] {r, g, b}, false);
                deliver(new int[] {RGB, tuned[0], tuned[1], tuned[2]}, false);
                return;
            }
            int peak = Math.max(Math.max(r, g), Math.max(b, 1));
            int temp = clamp(6000 - ((double) (r - b) / peak) * 12000, 2700, 6500);
            deliver(new int[] {WHITE, temp, clamp(peak / 255.0 * 100, 10, 100)}, false);
        }

        /** The colour after the chosen style. Dark stays dark. */
        int[] styled(int[] command) {
            if (command[0] == OFF_COMMAND || style == Style.NATURAL) return command;
            if (style == Style.CINEMA) {
                if (command[0] == WHITE) {
                    return new int[] {WHITE, Math.max(2700, command[1] - CINEMA_WARMER),
                            clamp(command[2] * CINEMA_LEVEL, 10, 100)};
                }
                return new int[] {RGB, clamp(command[1] * CINEMA_LEVEL), clamp(command[2] * CINEMA_LEVEL),
                        clamp(command[3] * CINEMA_LEVEL)};
            }
            if (command[0] != RGB) return command;
            // Vivid: the same hue and brightness, further from grey.
            int r = command[1], g = command[2], b = command[3];
            int peak = Math.max(r, Math.max(g, b)), low = Math.min(r, Math.min(g, b));
            if (peak == 0) return command;
            double saturation = (peak - low) / (double) peak;
            if (saturation < 0.12) return command;
            double richer = Math.min(1, saturation * 1.4 + 0.1);
            double newLow = peak * (1 - richer);
            double k = (peak - newLow) / (peak - low);
            return new int[] {RGB, clamp(peak - (peak - r) * k), clamp(peak - (peak - g) * k),
                    clamp(peak - (peak - b) * k)};
        }

        /** Send now (Instant, and always for dark), or set where a fade is heading. */
        private void deliver(int[] command, boolean quickAllowed) {
            command = styled(command);
            if (feel == Feel.INSTANT || command[0] == OFF_COMMAND) {
                target = null;
                faded = null;
                send(command, quickAllowed);
                return;
            }
            target = command;
            tick();
        }

        /**
         * Move a fade on. Called with every picture, and by the service about
         * ten times a second, so a fade finishes even when no pictures come.
         */
        void tick() {
            int[] goal = target;
            if (goal == null || feel == Feel.INSTANT) return;
            double now = clock.seconds();
            if (now < pausedUntil) return;
            if (faded == null || lastSent == null || lastSent[0] != goal[0]) {
                // From dark, or between colour and white: start at the new colour.
                faded = new double[goal.length];
                for (int i = 1; i < goal.length; i++) faded[i] = goal[i];
            } else {
                double k = 1 - Math.exp(-Math.max(0, now - fadedAt) / feel.fade);
                for (int i = 1; i < goal.length; i++) faded[i] += (goal[i] - faded[i]) * k;
            }
            fadedAt = now;
            int[] step = new int[goal.length];
            step[0] = goal[0];
            for (int i = 1; i < goal.length; i++) step[i] = round(faded[i]);
            if (!apart(step, goal)) {
                // Too close to see: land on the colour itself.
                step = goal.clone();
                for (int i = 1; i < goal.length; i++) faded[i] = goal[i];
            }
            // A visible step goes out every feel.step seconds; the last few
            // tiny ones (and camera noise) no more than twice a second.
            sendAfter(step, visible(step) ? feel.step : minInterval);
        }

        /** Is this far enough from what the bulb shows to be seen as part of a fade? */
        private boolean visible(int[] command) {
            int[] last = lastSent;
            if (last == null || last[0] != command[0]) return true;
            if (command[0] == RGB) {
                return distance(command[1], command[2], command[3], last[1], last[2], last[3]) >= 6;
            }
            if (command[0] == WHITE) {
                return Math.abs(command[1] - last[1]) >= 300 || Math.abs(command[2] - last[2]) >= 4;
            }
            return true;
        }

        private boolean differs(int[] command) {
            return apart(command, lastSent);
        }

        /** Can these two commands be told apart on the bulb? */
        private static boolean apart(int[] command, int[] last) {
            if (last == null || last[0] != command[0]) return true;
            if (command[0] == RGB) {
                return distance(command[1], command[2], command[3], last[1], last[2], last[3]) >= 1;
            }
            if (command[0] == WHITE) {
                return Math.abs(command[1] - last[1]) >= 150 || Math.abs(command[2] - last[2]) >= 2;
            }
            return false;
        }

        /** A change anyone would notice at once: on/off, colour/white, or a big jump. */
        private boolean big(int[] command) {
            int[] last = lastSent;
            if (last == null || last[0] != command[0]) return true;
            if (command[0] == RGB) {
                return distance(command[1], command[2], command[3], last[1], last[2], last[3]) >= BIG_JUMP;
            }
            if (command[0] == WHITE) {
                return Math.abs(command[1] - last[1]) >= 1000 || Math.abs(command[2] - last[2]) >= 20;
            }
            return false;
        }

        private void send(int[] command, boolean quickAllowed) {
            sendAfter(command, quickAllowed && big(command) ? quickInterval : minInterval);
        }

        /** Send unless the same, or less than gap seconds since the last command. */
        private void sendAfter(int[] command, double gap) {
            if (!active.now()) return;
            double now = clock.seconds();
            // Also resend now and then, because UDP packets can be lost.
            boolean stale = now - lastTime > 2;
            if (!stale) {
                if (!differs(command)) return;
                if (now - lastTime < Math.max(gap, Math.min(FASTEST, minInterval))) return;
            }
            if (command[0] == OFF_COMMAND) sender.send(OFF);
            else if (command[0] == WHITE) sender.send(whiteParams(command[1], command[2]));
            else sender.send(rgbParams(command[1], command[2], command[3]));
            lastSent = command;
            lastTime = now;
        }
    }
}
