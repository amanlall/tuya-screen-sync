package com.lightcamera.app;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/** Instant / Fast / Smooth / Ambient, and the Natural / Vivid / Cinema looks. */
public class LightModesTest {
    private final double[] now = {0};
    private final List<String> sent = new ArrayList<>();
    private final List<Double> when = new ArrayList<>();
    private final Core.Sync sync = new Core.Sync(p -> {
        sent.add(p);
        when.add(now[0]);
    }, () -> true, 0.5, 0.1, () -> now[0]);

    private static int[] solid(int r, int g, int b) {
        int[] f = new int[Pictures.WIDTH * Pictures.HEIGHT * 3];
        for (int i = 0; i < f.length; i += 3) {
            f[i] = r;
            f[i + 1] = g;
            f[i + 2] = b;
        }
        return f;
    }

    private JSONObject last() throws Exception {
        return new JSONObject(sent.get(sent.size() - 1));
    }

    /** Pictures of one colour from..to seconds, ticking like the service does. */
    private void run(int[] frame, double from, double to, double every) {
        for (double t = from; t <= to + 1e-9; t += every) {
            now[0] = t;
            sync.handle(frame);
            sync.tick();
        }
    }

    @Test
    public void smoothFadesThroughInBetweenColours() throws Exception {
        sync.feel = Core.Feel.SMOOTH;
        run(solid(255, 0, 0), 0, 0, 1);
        int before = sent.size();
        run(solid(0, 0, 255), 0.1, 8, 0.05);
        int steps = sent.size() - before;
        assertTrue("steps: " + steps, steps >= 4);
        // Somewhere on the way it was neither red nor blue.
        boolean between = false;
        for (int i = before; i < sent.size(); i++) {
            JSONObject j = new JSONObject(sent.get(i));
            if (j.getInt("r") > 30 && j.getInt("b") > 30) between = true;
        }
        assertTrue("no in-between colour in " + sent.subList(before, sent.size()), between);
        // And it ends exactly where Instant would have gone at once.
        List<String> instant = new ArrayList<>();
        Core.Sync direct = new Core.Sync(instant::add, () -> true, 0.5, 0.1, () -> now[0]);
        direct.handle(solid(0, 0, 255));
        assertEquals(instant.get(instant.size() - 1), sent.get(sent.size() - 1));
    }

    @Test
    public void ambientIsSlowerThanSmooth() throws Exception {
        sync.feel = Core.Feel.AMBIENT;
        run(solid(255, 0, 0), 0, 0, 1);
        run(solid(0, 0, 255), 0.1, 1.0, 0.05);
        // After a second, still mostly red.
        assertTrue(last().getInt("r") > last().getInt("b"));
    }

    @Test
    public void blackIsAlwaysInstant() throws Exception {
        for (Core.Feel feel : Core.Feel.values()) {
            sent.clear();
            sync.reset();
            sync.feel = feel;
            run(solid(0, 0, 255), 0, 1, 0.1);
            now[0] = 1.15;
            sync.handle(solid(0, 0, 0));
            assertEquals(feel + " goes dark at once", Core.OFF, sent.get(sent.size() - 1));
        }
    }

    @Test
    public void neverMoreThanTenASecond() {
        for (Core.Feel feel : Core.Feel.values()) {
            sent.clear();
            when.clear();
            sync.reset();
            sync.feel = feel;
            for (int i = 0; i < 300; i++) {
                now[0] = i * 0.01;
                // A different strong colour every picture: the worst case.
                sync.handle(i % 2 == 0 ? solid(255, 0, 0) : solid(0, 255, 0));
                sync.tick();
            }
            for (int i = 1; i < when.size(); i++) {
                assertTrue(feel + " gap " + (when.get(i) - when.get(i - 1)),
                        when.get(i) - when.get(i - 1) >= Core.FASTEST - 1e-9);
            }
        }
    }

    @Test
    public void vividIsRicherAndKeepsBrightness() {
        sync.style = Core.Style.VIVID;
        int[] out = sync.styled(new int[] {1, 200, 150, 150});
        assertEquals(200, out[1]);
        assertTrue(out[2] < 150 && out[3] < 150);
        // Grey stays grey, and white is untouched.
        assertArrayEquals(new int[] {1, 200, 195, 195}, sync.styled(new int[] {1, 200, 195, 195}));
        assertArrayEquals(new int[] {2, 4000, 80}, sync.styled(new int[] {2, 4000, 80}));
    }

    @Test
    public void cinemaIsSofterAndWarmer() {
        sync.style = Core.Style.CINEMA;
        assertArrayEquals(new int[] {2, 3000, 55}, sync.styled(new int[] {2, 4000, 100}));
        assertArrayEquals(new int[] {2, 2700, 10}, sync.styled(new int[] {2, 3000, 12}));
        int[] red = sync.styled(new int[] {1, 255, 0, 0});
        assertTrue(red[1] < 150 && red[2] == 0);
        assertArrayEquals(new int[] {0}, sync.styled(new int[] {0}));
    }

    @Test
    public void namesFromThePage() {
        assertEquals(Core.Feel.AMBIENT, Core.Feel.of("ambient"));
        assertEquals(Core.Feel.INSTANT, Core.Feel.of(""));
        assertEquals(Core.Style.CINEMA, Core.Style.of("cinema"));
        assertEquals(Core.Style.NATURAL, Core.Style.of(null));
    }
}
