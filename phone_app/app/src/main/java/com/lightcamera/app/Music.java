package com.lightcamera.app;

/**
 * Music mode: loudness from the microphone becomes a colour. Beats move the
 * colour round the colour wheel, loudness sets the brightness, and between
 * beats the colour drifts slowly. Only the loudness of each short block of
 * sound is used; nothing is recorded or kept.
 */
final class Music {
    // A beat: this much louder than the last second or so on average.
    private static final double BEAT_RATIO = 1.45;
    // Hue steps: a big jump on a beat, a slow drift otherwise (degrees a second).
    private static final double BEAT_STEP = 137.5, DRIFT = 8;

    private double hue = 30;
    private double average = -1;       // slow loudness, for beats
    private double loudest = 1e-4;     // slowly forgets, so quiet music still fills the range
    private double lastTime = -1, lastBeat = -10;
    private int beats;

    int beats() { return beats; }

    /**
     * One block of 16-bit samples (about 30 ms), heard at time seconds.
     * Returns the colour to show, at the brightness the music deserves.
     */
    int[] feed(short[] samples, int count, double seconds) {
        double sum = 0;
        for (int i = 0; i < count; i++) {
            double s = samples[i] / 32768.0;
            sum += s * s;
        }
        double energy = count > 0 ? sum / count : 0;
        double gap = lastTime < 0 ? 0 : Math.max(0, Math.min(1, seconds - lastTime));
        lastTime = seconds;

        if (average < 0) average = energy;
        boolean beat = energy > average * BEAT_RATIO && energy > 2e-5 && seconds - lastBeat > 0.3;
        // About one second of memory for the average, about a minute for the loudest.
        average += (energy - average) * Math.min(1, gap / 1.0);
        loudest = Math.max(energy, loudest * Math.pow(0.5, gap / 20));

        if (beat) {
            hue = (hue + BEAT_STEP) % 360;
            lastBeat = seconds;
            beats++;
        } else {
            hue = (hue + DRIFT * gap) % 360;
        }

        // Loudness on a decibel scale, the way ears hear it: 30 dB below the
        // loudest is dim, the loudest is full brightness.
        double db = 10 * Math.log10(Math.max(energy, 1e-12) / loudest);
        double level = Math.max(0.1, Math.min(1, 1 + db / 30));
        return Core.hsvToRgb(hue, 1, level);
    }
}
