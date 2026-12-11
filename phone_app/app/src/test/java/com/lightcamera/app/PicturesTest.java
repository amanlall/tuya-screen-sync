package com.lightcamera.app;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.nio.ByteBuffer;

public class PicturesTest {
    /** A w x h picture whose pixel at (x, y) is the number y * w + x. */
    private static Pictures.Source numbered(final int w, final int h) {
        return new Pictures.Source() {
            public int width() { return w; }

            public int height() { return h; }

            public int rgb(int x, int y) { return y * w + x; }
        };
    }

    private static Pictures.Source painted(final int w, final int h, final int[] pixels) {
        return new Pictures.Source() {
            public int width() { return w; }

            public int height() { return h; }

            public int rgb(int x, int y) { return pixels[y * w + x]; }
        };
    }

    @Test
    public void turnsClockwise() {
        // 3 wide, 2 tall:  0 1 2
        //                  3 4 5
        Pictures.Source s = numbered(3, 2);
        Pictures.Source q = Pictures.upright(s, 90);
        assertEquals(2, q.width());
        assertEquals(3, q.height());
        // A quarter turn clockwise:  3 0
        //                            4 1
        //                            5 2
        assertEquals(3, q.rgb(0, 0));
        assertEquals(0, q.rgb(1, 0));
        assertEquals(5, q.rgb(0, 2));
        assertEquals(2, q.rgb(1, 2));

        Pictures.Source half = Pictures.upright(s, 180);
        assertEquals(3, half.width());
        assertEquals(5, half.rgb(0, 0));
        assertEquals(0, half.rgb(2, 1));

        Pictures.Source three = Pictures.upright(s, 270);
        // Three quarters:  2 5
        //                  1 4
        //                  0 3
        assertEquals(2, three.rgb(0, 0));
        assertEquals(3, three.rgb(1, 2));

        assertEquals(s, Pictures.upright(s, 0));
    }

    @Test
    public void shrinksAnArea() {
        int w = 100, h = 50;
        int[] pixels = new int[w * h];
        // Left half red, right half blue.
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) pixels[y * w + x] = x < 50 ? 0xff0000 : 0x0000ff;
        Pictures.Source s = painted(w, h, pixels);

        int[] all = Pictures.shrink(s, new double[] {0, 0, 1, 1}, 4, 2);
        assertArrayEquals(new int[] {255, 0, 0}, new int[] {all[0], all[1], all[2]});
        assertArrayEquals(new int[] {0, 0, 255}, new int[] {all[9], all[10], all[11]});

        int[] right = Pictures.shrink(s, new double[] {0.6, 0.2, 0.3, 0.5}, 8, 4);
        for (int i = 0; i < right.length; i += 3) assertArrayEquals(new int[] {0, 0, 255}, new int[] {right[i], right[i + 1], right[i + 2]});
    }

    @Test
    public void findsTheVideoInsideBlackBars() {
        int w = 108, h = 192;
        int[] pixels = new int[w * h];
        // A landscape video in the middle of a portrait screen.
        for (int y = 66; y < 126; y++) for (int x = 0; x < w; x++) pixels[y * w + x] = 0x808080;
        double[] area = Pictures.content(painted(w, h, pixels), 24);
        assertEquals(0, area[0], 1e-9);
        assertEquals(66 / 192.0, area[1], 1e-9);
        assertEquals(1, area[2], 1e-9);
        assertEquals(60 / 192.0, area[3], 1e-9);

        // All dark: the whole picture, so a dark scene stays dark.
        assertArrayEquals(new double[] {0, 0, 1, 1}, Pictures.content(painted(w, h, new int[w * h]), 24), 1e-9);

        // A small logo in the dark is not a video.
        int[] logo = new int[w * h];
        for (int y = 10; y < 20; y++) for (int x = 90; x < 100; x++) logo[y * w + x] = 0xffffff;
        assertArrayEquals(new double[] {0, 0, 1, 1}, Pictures.content(painted(w, h, logo), 24), 1e-9);
    }

    @Test
    public void noticesAChangedScene() {
        int[] a = new int[64 * 36 * 3], b = a.clone();
        int[] printA = Pictures.fingerprint(a, 64, 36);
        assertEquals(0, Pictures.change(printA, Pictures.fingerprint(b, 64, 36)));
        for (int i = 0; i < 16 * 9 * 3; i++) b[i] = 200;  // a bright patch at the top left
        assertTrue(Pictures.change(printA, Pictures.fingerprint(b, 64, 36)) > 10);
        assertEquals(255, Pictures.change(null, printA));
    }

    @Test
    public void convertsCameraColours() {
        assertEquals(0x808080, Pictures.yuvToRgb(128, 128, 128));
        assertEquals(0x000000, Pictures.yuvToRgb(0, 128, 128));
        assertEquals(0xffffff, Pictures.yuvToRgb(255, 128, 128));
        int red = Pictures.yuvToRgb(76, 85, 255);  // BT.601 full-range red
        assertTrue((red >> 16 & 0xff) > 240 && (red >> 8 & 0xff) < 10 && (red & 0xff) < 10);

        // A 2x2 picture in YUV 4:2:0 with one shared U and V.
        ByteBuffer y = ByteBuffer.wrap(new byte[] {(byte) 255, (byte) 255, 0, 0});
        ByteBuffer u = ByteBuffer.wrap(new byte[] {(byte) 128});
        ByteBuffer v = ByteBuffer.wrap(new byte[] {(byte) 128});
        Pictures.Source s = Pictures.yuv(2, 2, y, 2, 1, u, v, 1, 1);
        assertEquals(0xffffff, s.rgb(1, 0));
        assertEquals(0x000000, s.rgb(0, 1));

        ByteBuffer rgba = ByteBuffer.wrap(new byte[] {10, 20, 30, (byte) 255, 40, 50, 60, (byte) 255});
        assertEquals(0x28323c, Pictures.rgba(2, 1, rgba, 8, 4).rgb(1, 0));
    }
}
