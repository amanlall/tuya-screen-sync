package com.lightcamera.app;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/** Big changes reach the bulb at once; small drifts and music stay at twice a second. */
public class SyncSpeedTest {
    private final double[] now = {0};
    private final List<String> sent = new ArrayList<>();
    private final Core.Sync sync = new Core.Sync(sent::add, () -> true, 0.5, 0.1, () -> now[0]);

    private static int[] solid(int r, int g, int b) {
        int[] f = new int[Pictures.WIDTH * Pictures.HEIGHT * 3];
        for (int i = 0; i < f.length; i += 3) {
            f[i] = r;
            f[i + 1] = g;
            f[i + 2] = b;
        }
        return f;
    }

    private void at(double seconds, int[] frame) {
        now[0] = seconds;
        sync.handle(frame);
    }

    @Test
    public void sceneCutsGoOutAtOnce() {
        at(0, solid(255, 0, 0));
        assertEquals(1, sent.size());
        at(0.12, solid(0, 0, 255));            // red to blue: a cut
        assertEquals(2, sent.size());
        at(0.25, solid(0, 0, 0));              // black: dark at once
        assertEquals(3, sent.size());
        assertEquals(Core.OFF, sent.get(2));
        at(0.30, solid(255, 255, 255));        // back on, but only 0.05 s later
        assertEquals(3, sent.size());
        at(0.36, solid(255, 255, 255));        // 0.11 s later: goes out
        assertEquals(4, sent.size());
    }

    @Test
    public void smallDriftsStayAtTwiceASecond() {
        at(0, solid(0, 0, 255));
        at(0.2, solid(0, 0, 225));             // a little dimmer: waits
        assertEquals(1, sent.size());
        at(0.45, solid(0, 0, 225));
        assertEquals(1, sent.size());
        at(0.55, solid(0, 0, 225));            // half a second on: goes out
        assertEquals(2, sent.size());
    }

    @Test
    public void musicNeverTakesTheQuickWay() {
        now[0] = 0;
        sync.show(new int[] {255, 0, 0});
        now[0] = 0.15;
        sync.show(new int[] {0, 0, 255});
        assertEquals(1, sent.size());
        now[0] = 0.55;
        sync.show(new int[] {0, 0, 255});
        assertEquals(2, sent.size());
    }
}
