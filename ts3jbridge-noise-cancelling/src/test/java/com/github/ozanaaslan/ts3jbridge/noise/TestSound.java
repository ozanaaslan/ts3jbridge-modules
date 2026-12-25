package com.github.ozanaaslan.ts3jbridge.noise;

import java.util.Random;

/** Artificial sounds: something like a sung vowel, and noises. */
final class TestSound {

    /** Two seconds: a voice with gliding pitch from 0.5 s to 1.5 s, in constant noise. The same on every computer. */
    static short[] voiceInNoise() {
        short[] out = new short[96_000];
        Random random = new Random(7);
        double phase = 0;
        for (int i = 0; i < out.length; i++) {
            double t = i / 48000.0;
            double v = (random.nextInt(2001) - 1000) * 0.5;
            if (t >= 0.5 && t < 1.5) {
                phase += (120 + 30 * StrictMath.sin(4 * t)) / 48000;
                for (int h = 1; h <= 30; h++) {
                    double hz = 120 * h;
                    double loud = 1 / (1 + sq((hz - 600) / 150)) + .6 / (1 + sq((hz - 1100) / 200)) + .3 / (1 + sq((hz - 2500) / 300)) + .02;
                    v += 2500 * loud * StrictMath.sin(2 * StrictMath.PI * h * phase);
                }
            }
            out[i] = (short) Math.max(-32768, Math.min(32767, StrictMath.round(v)));
        }
        return out;
    }

    private static double sq(double x) {
        return x * x;
    }

    static double loudness(short[] s, int from, int to) {
        double sum = 0;
        for (int i = from; i < to; i++) {
            sum += (double) s[i] * s[i];
        }
        return Math.sqrt(sum / (to - from));
    }
}
