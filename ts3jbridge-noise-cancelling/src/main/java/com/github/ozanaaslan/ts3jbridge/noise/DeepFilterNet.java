package com.github.ozanaaslan.ts3jbridge.noise;

import java.util.Arrays;

/**
 * DeepFilterNet 3 by Hendrik Schröter in Java: first lowers noisy frequency bands, then rebuilds the low
 * frequencies of the voice from five neighbouring frames. Looks two frames ahead.
 */
final class DeepFilterNet implements Engine {

    private static final int WINDOW = 2 * FRAME;
    private static final int BINS = FRAME + 1;
    private static final int BANDS = DeepFilterNetwork.BANDS;
    private static final int FINE = DeepFilterNetwork.FINE;
    private static final int ORDER = DeepFilterNetwork.ORDER;
    private static final int AHEAD = 2;
    /** How slowly the average loudness follows. */
    private static final float SLOW = 0.99f;

    // Limits of the original, in decibels between voice and noise.
    private static final float ONLY_NOISE = -10;
    private static final float ALMOST_CLEAN = 20;
    private static final float CLEAN = 30;

    private static final float[] SHAPE = new float[WINDOW];
    private static final int[] WIDTHS = widths();

    static {
        for (int i = 0; i < WINDOW; i++) {
            double sin = Math.sin(0.5 * Math.PI * (i + 0.5) / FRAME);
            SHAPE[i] = (float) Math.sin(0.5 * Math.PI * sin * sin);
        }
    }

    private final DeepFilterNetwork network = DeepFilterNetwork.shared();
    private final DeepFilterNetwork.State state = new DeepFilterNetwork.State();
    private final Fft fft = new Fft(4, 4, 4, 3, 5);
    /** The last spectra, newest at the end. */
    private final float[][] re = new float[ORDER][WINDOW];
    private final float[][] im = new float[ORDER][WINDOW];
    private final float[] past = new float[FRAME];
    private final float[] overlap = new float[FRAME];
    private final float[] in = new float[WINDOW];
    private final float[] zero = new float[WINDOW];
    private final float[] outRe = new float[WINDOW];
    private final float[] outIm = new float[WINDOW];
    private final float[] timeRe = new float[WINDOW];
    private final float[] timeIm = new float[WINDOW];
    private final float[] loudness = new float[BANDS];
    private final float[] size = new float[FINE];
    private final float[] erb = new float[BANDS];
    private final float[] fineRe = new float[FINE];
    private final float[] fineIm = new float[FINE];
    /** Frames without any sound in a row. */
    private int silent;

    DeepFilterNet() {
        for (int i = 0; i < BANDS; i++) {
            loudness[i] = -60 - 30f * i / (BANDS - 1);
        }
        for (int i = 0; i < FINE; i++) {
            size[i] = 0.001f - 0.0009f * i / (FINE - 1);
        }
    }

    @Override
    public int delay() {
        return (AHEAD + 1) * FRAME;
    }

    @Override
    public void process(float[] samples) {
        double power = 0;
        for (int i = 0; i < FRAME; i++) {
            samples[i] /= 32768;
            power += samples[i] * samples[i];
        }
        silent = power / FRAME < 1e-7 ? silent + 1 : 0;
        if (silent > ORDER) {
            Arrays.fill(samples, 0);
            return;
        }
        analyse(samples);
        features();
        float distance = network.encode(state, erb, fineRe, fineIm);

        int current = ORDER - 1 - AHEAD;
        System.arraycopy(re[current], 0, outRe, 0, BINS);
        System.arraycopy(im[current], 0, outIm, 0, BINS);
        if (distance < ONLY_NOISE) {
            Arrays.fill(outRe, 0, BINS, 0);
            Arrays.fill(outIm, 0, BINS, 0);
        } else if (distance <= CLEAN) {
            network.gains(state);
            lower(state.gains);
            if (distance <= ALMOST_CLEAN) {
                network.coefficients(state);
                rebuild(state.coefficients);
            }
        }
        toSound(samples);
    }

    private void analyse(float[] samples) {
        for (int i = 0; i < FRAME; i++) {
            in[i] = past[i] * SHAPE[i];
            in[FRAME + i] = samples[i] * SHAPE[FRAME + i];
            past[i] = samples[i];
        }
        float[] oldestRe = re[0];
        float[] oldestIm = im[0];
        System.arraycopy(re, 1, re, 0, ORDER - 1);
        System.arraycopy(im, 1, im, 0, ORDER - 1);
        re[ORDER - 1] = oldestRe;
        im[ORDER - 1] = oldestIm;
        fft.transform(in, zero, oldestRe, oldestIm);
        for (int i = 0; i < BINS; i++) {
            oldestRe[i] /= WINDOW;
            oldestIm[i] /= WINDOW;
        }
    }

    /** What the network gets to see: everything relative to the average so far. */
    private void features() {
        float[] x = re[ORDER - 1];
        float[] y = im[ORDER - 1];
        int bin = 0;
        for (int b = 0; b < BANDS; b++) {
            float sum = 0;
            for (int end = bin + WIDTHS[b]; bin < end; bin++) {
                sum += x[bin] * x[bin] + y[bin] * y[bin];
            }
            float decibels = (float) (10 * Math.log10(sum / WIDTHS[b] + 1e-10));
            loudness[b] = decibels * (1 - SLOW) + loudness[b] * SLOW;
            erb[b] = (decibels - loudness[b]) / 40;
        }
        for (int i = 0; i < FINE; i++) {
            size[i] = (float) Math.sqrt(x[i] * x[i] + y[i] * y[i]) * (1 - SLOW) + size[i] * SLOW;
            float scale = (float) (1 / Math.sqrt(size[i]));
            fineRe[i] = x[i] * scale;
            fineIm[i] = y[i] * scale;
        }
    }

    private void lower(float[] gains) {
        int bin = 0;
        for (int b = 0; b < BANDS; b++) {
            for (int end = bin + WIDTHS[b]; bin < end; bin++) {
                outRe[bin] *= gains[b];
                outIm[bin] *= gains[b];
            }
        }
    }

    private void rebuild(float[] coefficients) {
        for (int i = 0; i < FINE; i++) {
            float sumRe = 0;
            float sumIm = 0;
            for (int t = 0; t < ORDER; t++) {
                float a = coefficients[(i * ORDER + t) * 2];
                float b = coefficients[(i * ORDER + t) * 2 + 1];
                sumRe += re[t][i] * a - im[t][i] * b;
                sumIm += re[t][i] * b + im[t][i] * a;
            }
            outRe[i] = sumRe;
            outIm[i] = sumIm;
        }
    }

    private void toSound(float[] samples) {
        outIm[0] = 0;
        outIm[FRAME] = 0;
        for (int i = 1; i < FRAME; i++) {
            outRe[WINDOW - i] = outRe[i];
            outIm[WINDOW - i] = -outIm[i];
        }
        fft.transform(outIm, outRe, timeIm, timeRe); // swapped: the inverse transform
        for (int i = 0; i < FRAME; i++) {
            samples[i] = (timeRe[i] * SHAPE[i] + overlap[i]) * 32768;
            overlap[i] = timeRe[FRAME + i] * SHAPE[FRAME + i];
        }
    }

    /** How many frequencies belong to each band: as the ear hears them, but at least two. */
    private static int[] widths() {
        int[] widths = new int[BANDS];
        double scale = 24.7 * 9.265;
        double step = 9.265 * Math.log1p(24000 / scale) / BANDS;
        int before = 0;
        int borrowed = 0;
        int sum = 0;
        for (int i = 0; i < BANDS; i++) {
            int end = (int) Math.round(scale * (Math.exp((i + 1) * step / 9.265) - 1) / 50);
            int width = end - before - borrowed;
            borrowed = Math.max(0, 2 - width);
            widths[i] = Math.max(2, width);
            sum += widths[i];
            before = end;
        }
        widths[BANDS - 1] += BINS - sum;
        return widths;
    }
}
