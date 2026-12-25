package com.github.ozanaaslan.ts3jbridge.soundboard;

import com.github.ozanaaslan.ts3jbridge.api.audio.AudioClip;
import java.util.List;

/** What a whole sound file looks like: its length, and its loudness from 0 to 1 in equal steps. */
record Wave(double seconds, float[] peaks) {

    private static final int STEPS = 240;
    private static final int LEVELS = 60;

    static Wave of(AudioClip clip) {
        float[] peaks = new float[STEPS];
        float loudest = 1;
        for (int i = 0; i < STEPS; i++) {
            int start = (int) ((long) clip.frames() * i / STEPS);
            int end = Math.max(start + 1, (int) ((long) clip.frames() * (i + 1) / STEPS));
            double sum = 0;
            for (int f = start; f < Math.min(end, clip.frames()); f++) {
                double s = clip.sample(f, 0, 1);
                sum += s * s;
            }
            peaks[i] = (float) Math.sqrt(sum / (end - start));
            loudest = Math.max(loudest, peaks[i]);
        }
        for (int i = 0; i < STEPS; i++) {
            peaks[i] /= loudest;
        }
        return new Wave(clip.seconds(), peaks);
    }

    /** The loudness between two times, in {@code count} bars. */
    float[] bars(double from, double to, int count) {
        float[] bars = new float[count];
        double end = to <= from ? seconds : Math.min(to, seconds);
        for (int i = 0; i < count; i++) {
            int a = step(from + (end - from) * i / count);
            int b = Math.max(a, step(from + (end - from) * (i + 1) / count) - 1);
            for (int k = a; k <= b; k++) {
                bars[i] = Math.max(bars[i], peaks[k]);
            }
        }
        return bars;
    }

    private int step(double time) {
        return (int) Math.max(0, Math.min(peaks.length - 1, time / seconds * peaks.length));
    }

    List<String> save() {
        StringBuilder s = new StringBuilder();
        for (float p : peaks) {
            s.append((char) ('0' + Math.round(p * LEVELS)));
        }
        return List.of(String.valueOf(seconds), s.toString());
    }

    /** Null if nothing usable was saved. */
    static Wave restore(List<String> saved) {
        try {
            float[] peaks = new float[saved.get(1).length()];
            for (int i = 0; i < peaks.length; i++) {
                peaks[i] = Math.max(0, Math.min(1, (saved.get(1).charAt(i) - '0') / (float) LEVELS));
            }
            double seconds = Double.parseDouble(saved.get(0));
            return peaks.length == 0 || !(seconds > 0) ? null : new Wave(seconds, peaks);
        } catch (IndexOutOfBoundsException | NumberFormatException e) {
            return null;
        }
    }
}
