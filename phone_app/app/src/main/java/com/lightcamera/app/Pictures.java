package com.lightcamera.app;

import java.nio.ByteBuffer;

/**
 * Small picture jobs for the camera and screen feeds: turn a camera picture
 * upright, find a video inside black bars, and shrink an area to the 64x36
 * thumbnail Core works on. No Android parts, so it can be tested on a PC.
 */
final class Pictures {
    static final int WIDTH = 64, HEIGHT = 36;

    private Pictures() {}

    /** A picture that can be read one pixel at a time, as 0xRRGGBB. */
    interface Source {
        int width();

        int height();

        int rgb(int x, int y);
    }

    /** A camera picture in YUV_420_888 (Y full size, U and V at half size). */
    static Source yuv(final int width, final int height,
                      final ByteBuffer y, final int yRow, final int yPixel,
                      final ByteBuffer u, final ByteBuffer v, final int uvRow, final int uvPixel) {
        return new Source() {
            public int width() { return width; }

            public int height() { return height; }

            public int rgb(int x, int yy) {
                int luma = y.get(yy * yRow + x * yPixel) & 0xff;
                int chroma = (yy >> 1) * uvRow + (x >> 1) * uvPixel;
                return yuvToRgb(luma, u.get(chroma) & 0xff, v.get(chroma) & 0xff);
            }
        };
    }

    /** A screen picture in RGBA_8888. */
    static Source rgba(final int width, final int height, final ByteBuffer pixels, final int row, final int pixel) {
        return new Source() {
            public int width() { return width; }

            public int height() { return height; }

            public int rgb(int x, int y) {
                int at = y * row + x * pixel;
                return (pixels.get(at) & 0xff) << 16 | (pixels.get(at + 1) & 0xff) << 8 | (pixels.get(at + 2) & 0xff);
            }
        };
    }

    /** Full-range BT.601, as phone cameras produce. */
    static int yuvToRgb(int y, int u, int v) {
        int d = u - 128, e = v - 128;
        int r = clamp(y + 1.402 * e), g = clamp(y - 0.344136 * d - 0.714136 * e), b = clamp(y + 1.772 * d);
        return r << 16 | g << 8 | b;
    }

    private static int clamp(double v) {
        return v <= 0 ? 0 : v >= 255 ? 255 : (int) (v + 0.5);
    }

    /**
     * The picture as it looks on the phone held upright: a camera sensor's
     * picture must be turned clockwise by this many degrees (0, 90, 180, 270).
     */
    static Source upright(final Source s, int degrees) {
        final int turn = ((degrees % 360) + 360) % 360 / 90;
        if (turn == 0) return s;
        final int w = s.width(), h = s.height();
        return new Source() {
            public int width() { return turn == 2 ? w : h; }

            public int height() { return turn == 2 ? h : w; }

            public int rgb(int x, int y) {
                if (turn == 1) return s.rgb(y, h - 1 - x);
                if (turn == 2) return s.rgb(w - 1 - x, h - 1 - y);
                return s.rgb(w - 1 - y, x);
            }
        };
    }

    /**
     * An area (x, y, width, height as shares 0-1) shrunk to w x h RGB values.
     * Each result pixel averages up to 4x4 points of its part, so fine detail
     * is averaged rather than skipped.
     */
    static int[] shrink(Source s, double[] area, int w, int h) {
        int sw = s.width(), sh = s.height();
        double x0 = area[0] * sw, y0 = area[1] * sh;
        double cw = area[2] * sw / w, ch = area[3] * sh / h;
        int kx = Math.max(1, Math.min(4, (int) Math.ceil(cw))), ky = Math.max(1, Math.min(4, (int) Math.ceil(ch)));
        int[] out = new int[w * h * 3];
        int n = kx * ky, o = 0;
        for (int j = 0; j < h; j++) {
            for (int i = 0; i < w; i++) {
                int r = 0, g = 0, b = 0;
                for (int a = 0; a < ky; a++) {
                    int y = inside((int) (y0 + (j + (a + 0.5) / ky) * ch), sh);
                    for (int c = 0; c < kx; c++) {
                        int x = inside((int) (x0 + (i + (c + 0.5) / kx) * cw), sw);
                        int p = s.rgb(x, y);
                        r += p >> 16 & 0xff;
                        g += p >> 8 & 0xff;
                        b += p & 0xff;
                    }
                }
                out[o++] = (r + n / 2) / n;
                out[o++] = (g + n / 2) / n;
                out[o++] = (b + n / 2) / n;
            }
        }
        return out;
    }

    private static int inside(int v, int size) {
        return v < 0 ? 0 : v >= size ? size - 1 : v;
    }

    /**
     * Where the picture is, inside black bars (a film's letterbox, or a
     * landscape video on a portrait screen), as x, y, width, height 0-1.
     * The whole picture when it is all dark, so a dark scene stays dark.
     */
    static double[] content(Source s, int darkBelow) {
        int w = s.width(), h = s.height();
        int top = -1, bottom = -1, left = -1, right = -1;
        for (int y = 0; y < h; y++) {
            if (bright(s, y, true, darkBelow)) {
                if (top < 0) top = y;
                bottom = y;
            }
        }
        for (int x = 0; x < w; x++) {
            if (bright(s, x, false, darkBelow)) {
                if (left < 0) left = x;
                right = x;
            }
        }
        if (top < 0 || left < 0) return new double[] {0, 0, 1, 1};
        double bw = (right - left + 1) / (double) w, bh = (bottom - top + 1) / (double) h;
        // A small bright spot (a clock, a logo) in a dark scene is not a video.
        if (bw < 0.2 || bh < 0.2) return new double[] {0, 0, 1, 1};
        return new double[] {left / (double) w, top / (double) h, bw, bh};
    }

    /** Whether any of up to 32 points along a row (or column) is not dark. */
    private static boolean bright(Source s, int at, boolean row, int darkBelow) {
        int length = row ? s.width() : s.height();
        int step = Math.max(1, length / 32);
        for (int k = step / 2; k < length; k += step) {
            int p = row ? s.rgb(k, at) : s.rgb(at, k);
            if ((p >> 16 & 0xff) >= darkBelow || (p >> 8 & 0xff) >= darkBelow || (p & 0xff) >= darkBelow) return true;
        }
        return false;
    }

    /**
     * A rough fingerprint of a thumbnail: the average colour of each part of a
     * 4x4 grid. Two fingerprints far apart mean the scene changed.
     */
    static int[] fingerprint(int[] thumb, int w, int h) {
        int[] sums = new int[48], counts = new int[16];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int cell = (y * 4 / h) * 4 + x * 4 / w, at = (y * w + x) * 3;
                sums[cell * 3] += thumb[at];
                sums[cell * 3 + 1] += thumb[at + 1];
                sums[cell * 3 + 2] += thumb[at + 2];
                counts[cell]++;
            }
        }
        for (int k = 0; k < 48; k++) sums[k] /= Math.max(1, counts[k / 3]);
        return sums;
    }

    /** The biggest difference between two fingerprints, 0-255. */
    static int change(int[] a, int[] b) {
        if (a == null || b == null) return 255;
        int most = 0;
        for (int k = 0; k < a.length; k++) most = Math.max(most, Math.abs(a[k] - b[k]));
        return most;
    }
}
