package com.lightcamera.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class MusicTest {
    private static short[] block(double loudness) {
        short[] s = new short[512];
        for (int i = 0; i < s.length; i++) s[i] = (short) (Math.sin(i * 0.3) * loudness * 32767);
        return s;
    }

    @Test
    public void silenceHasNoBeatsAndIsDim() {
        Music music = new Music();
        int[] colour = null;
        for (int i = 0; i < 100; i++) colour = music.feed(new short[512], 512, i * 0.032);
        assertEquals(0, music.beats());
        assertTrue(Math.max(colour[0], Math.max(colour[1], colour[2])) <= 30);
    }

    @Test
    public void drumHitsAreBeats() {
        Music music = new Music();
        short[] quiet = block(0.05), loud = block(0.8);
        int[] onBeat = null;
        // Two beats a second for five seconds.
        for (int i = 0; i < 156; i++) {
            boolean hit = i % 16 == 0 && i > 0;
            int[] c = music.feed(hit ? loud : quiet, 512, i * 0.032);
            if (hit) onBeat = c;
        }
        assertTrue("beats heard: " + music.beats(), music.beats() >= 8 && music.beats() <= 10);
        // The loudest moments are at full brightness.
        assertEquals(255, Math.max(onBeat[0], Math.max(onBeat[1], onBeat[2])));
    }
}
