package com.lightcamera.app;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** Colour matches made by eye: exact at the saved colours, pinned primaries, greys untouched. */
public class TuningTest {
    private static int[] rgb(int r, int g, int b) {
        return new int[] {r, g, b};
    }

    private static Core.Tuning.Match match(int[] key, int[] seen, int[] bulb) {
        return new Core.Tuning.Match(key, seen, bulb);
    }

    private static Core.Tuning tuning(Core.Tuning.Match... matches) {
        return new Core.Tuning(matches);
    }

    @Test
    public void noMatchesChangesNothing() {
        Core.Tuning none = tuning();
        assertArrayEquals(rgb(200, 100, 50), none.apply(rgb(200, 100, 50), false));
        assertArrayEquals(rgb(200, 100, 50), none.apply(rgb(200, 100, 50), true));
    }

    @Test
    public void savedColourComesOutExactlyAsSet() {
        Core.Tuning t = tuning(match(rgb(255, 128, 0), null, rgb(255, 96, 0)));
        assertArrayEquals(rgb(255, 96, 0), t.apply(rgb(255, 128, 0), false));
    }

    @Test
    public void everySavedColourComesOutExactlyAsSet() {
        Core.Tuning t = tuning(
                match(rgb(255, 128, 0), null, rgb(255, 96, 0)),
                match(rgb(0, 200, 255), null, rgb(0, 255, 230)),
                match(rgb(255, 0, 180), null, rgb(230, 0, 255)));
        assertArrayEquals(rgb(255, 96, 0), t.apply(rgb(255, 128, 0), false));
        assertArrayEquals(rgb(0, 255, 230), t.apply(rgb(0, 200, 255), false));
        assertArrayEquals(rgb(230, 0, 255), t.apply(rgb(255, 0, 180), false));
    }

    @Test
    public void primariesStayPinned() {
        Core.Tuning t = tuning(match(rgb(255, 128, 0), null, rgb(255, 96, 0)));
        assertArrayEquals(rgb(255, 0, 0), t.apply(rgb(255, 0, 0), false));
        assertArrayEquals(rgb(0, 255, 0), t.apply(rgb(0, 255, 0), false));
        assertArrayEquals(rgb(0, 0, 255), t.apply(rgb(0, 0, 255), false));
    }

    @Test
    public void greysAndBlackAreUntouched() {
        Core.Tuning t = tuning(match(rgb(255, 128, 0), null, rgb(255, 96, 0)));
        assertArrayEquals(rgb(128, 128, 128), t.apply(rgb(128, 128, 128), false));
        assertArrayEquals(rgb(0, 0, 0), t.apply(rgb(0, 0, 0), false));
        assertArrayEquals(rgb(230, 235, 240), t.apply(rgb(230, 235, 240), false));
    }

    @Test
    public void neighbourMovesTowardsTheMatch() {
        // Orange was matched to a greener bulb colour; a colour just towards yellow moves the same way.
        Core.Tuning t = tuning(match(rgb(255, 128, 0), null, rgb(255, 96, 0)));
        int[] out = t.apply(rgb(255, 110, 0), false);
        assertTrue("green should drop from 110 towards the match, got " + out[1], out[1] < 110);
        assertTrue("green should stay above the match's own, got " + out[1], out[1] > 60);
        assertTrue("red should stay full", out[0] == 255);
        assertTrue("blue should stay off", out[2] == 0);
    }

    @Test
    public void cameraModeMatchesOnWhatTheCameraSaw() {
        // The screen showed orange; the camera saw it as a browner orange; the bulb should show a brighter one.
        Core.Tuning t = tuning(match(rgb(255, 128, 0), rgb(230, 120, 40), rgb(255, 96, 0)));
        assertArrayEquals(rgb(255, 96, 0), t.apply(rgb(230, 120, 40), true));
        // With the screen colour instead, the camera's colour is not a saved one.
        assertTrue(!java.util.Arrays.equals(rgb(255, 96, 0), t.apply(rgb(230, 120, 40), false)));
        assertArrayEquals(rgb(255, 96, 0), t.apply(rgb(255, 128, 0), false));
    }

    @Test
    public void cameraModeFallsBackToTheScreenColourWhenNotMeasured() {
        Core.Tuning t = tuning(match(rgb(255, 128, 0), null, rgb(255, 96, 0)));
        assertArrayEquals(rgb(255, 96, 0), t.apply(rgb(255, 128, 0), true));
    }
}
