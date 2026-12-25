package com.github.ozanaaslan.ts3jbridge.noise;

/** Finds the period of a voice (its pitch), in samples. */
final class Pitch {

    static final int MIN = 60;
    static final int MAX = 768;
    /** How much sound {@link #find} looks at: the last 20 ms and the longest period before them. */
    static final int HISTORY = MAX + 960;
    private static final int[] SECOND_CHECK = {0, 0, 3, 2, 3, 2, 5, 2, 3, 2, 3, 2, 5, 2, 3, 2};

    private final float[] half = new float[HISTORY / 2];
    private final float[] quarterNow = new float[240];
    private final float[] quarter = new float[(960 + MAX - 3 * MIN) / 4];
    private final float[] match = new float[(MAX - 3 * MIN) / 2];
    private final float[] energy = new float[MAX / 2 + 1];
    private final int[] best = new int[2];
    private int lastPeriod;
    private float lastGain;

    int find(float[] history) {
        halve(history);
        int coarse = MAX - search();
        return withoutDoubling(coarse);
    }

    /** Half the sample rate, with the spectrum flattened so that only the period stands out. */
    private void halve(float[] x) {
        int n = half.length;
        half[0] = .5f * (.5f * x[1] + x[0]);
        for (int i = 1; i < n; i++) {
            half[i] = .5f * (.5f * (x[2 * i - 1] + x[2 * i + 1]) + x[2 * i]);
        }
        float[] ac = new float[5];
        for (int k = 0; k <= 4; k++) {
            float sum = 0;
            for (int i = k; i < n; i++) {
                sum += half[i] * half[i - k];
            }
            ac[k] = sum;
        }
        ac[0] *= 1.0001f;
        for (int i = 1; i <= 4; i++) {
            ac[i] -= ac[i] * (.008f * i) * (.008f * i);
        }
        float[] lpc = prediction(ac);
        float shrink = 1;
        for (int i = 0; i < 4; i++) {
            shrink *= .9f;
            lpc[i] *= shrink;
        }
        float a0 = lpc[0] + .8f;
        float a1 = lpc[1] + .8f * lpc[0];
        float a2 = lpc[2] + .8f * lpc[1];
        float a3 = lpc[3] + .8f * lpc[2];
        float a4 = .8f * lpc[3];
        float m0 = 0;
        float m1 = 0;
        float m2 = 0;
        float m3 = 0;
        float m4 = 0;
        for (int i = 0; i < n; i++) {
            float now = half[i];
            half[i] = now + a0 * m0 + a1 * m1 + a2 * m2 + a3 * m3 + a4 * m4;
            m4 = m3;
            m3 = m2;
            m2 = m1;
            m1 = m0;
            m0 = now;
        }
    }

    /** Levinson-Durbin. */
    private static float[] prediction(float[] ac) {
        float[] lpc = new float[4];
        float error = ac[0];
        if (error == 0) {
            return lpc;
        }
        for (int i = 0; i < 4; i++) {
            float rr = ac[i + 1];
            for (int j = 0; j < i; j++) {
                rr += lpc[j] * ac[i - j];
            }
            float r = -rr / error;
            lpc[i] = r;
            for (int j = 0; j < (i + 1) >> 1; j++) {
                float a = lpc[j];
                float b = lpc[i - 1 - j];
                lpc[j] = a + r * b;
                lpc[i - 1 - j] = b + r * a;
            }
            error -= r * r * error;
            if (error < .001f * ac[0]) {
                break;
            }
        }
        return lpc;
    }

    private int search() {
        int lags = MAX - 3 * MIN;
        for (int i = 0; i < quarterNow.length; i++) {
            quarterNow[i] = half[MAX / 2 + 2 * i];
        }
        for (int i = 0; i < quarter.length; i++) {
            quarter[i] = half[2 * i];
        }
        for (int i = 0; i < lags / 4; i++) {
            match[i] = product(quarterNow, 0, quarter, i, 240);
        }
        pickBest(quarter, 240, lags / 4);
        int first = 2 * best[0];
        int second = 2 * best[1];
        for (int i = 0; i < lags / 2; i++) {
            match[i] = Math.abs(i - first) > 2 && Math.abs(i - second) > 2 ? 0 : Math.max(-1, product(half, MAX / 2, half, i, 480));
        }
        pickBest(half, 480, lags / 2);
        int at = best[0];
        int offset = at > 0 && at < lags / 2 - 1 ? lean(match[at - 1], match[at], match[at + 1]) : 0;
        return 2 * at - offset;
    }

    /** Whether the true maximum lies more to the left or right of the middle value. */
    private static int lean(float a, float b, float c) {
        return c - a > .7f * (b - a) ? 1 : a - c > .7f * (b - c) ? -1 : 0;
    }

    private void pickBest(float[] y, int n, int lags) {
        float num0 = -1;
        float num1 = -1;
        float den0 = 0;
        float den1 = 0;
        best[0] = 0;
        best[1] = 1;
        float power = 1;
        for (int i = 0; i < n; i++) {
            power += y[i] * y[i];
        }
        for (int i = 0; i < lags; i++) {
            if (match[i] > 0) {
                float m = match[i] * 1e-12f;
                float num = m * m;
                if (num * den1 > num1 * power) {
                    if (num * den0 > num0 * power) {
                        num1 = num0;
                        den1 = den0;
                        best[1] = best[0];
                        num0 = num;
                        den0 = power;
                        best[0] = i;
                    } else {
                        num1 = num;
                        den1 = power;
                        best[1] = i;
                    }
                }
            }
            power = Math.max(1, power + (y[i + n] * y[i + n] - y[i] * y[i]));
        }
    }

    /** A period found may be a multiple of the real one. */
    private int withoutDoubling(int found) {
        int max = MAX / 2;
        int min = MIN / 2;
        int n = 480;
        int t0 = Math.min(found / 2, max - 1);
        int previous = lastPeriod / 2;
        float xx = product(half, max, half, max, n);
        float xy = product(half, max, half, max - t0, n);
        energy[0] = xx;
        float yy = xx;
        for (int i = 1; i <= max; i++) {
            yy = yy + half[max - i] * half[max - i] - half[max + n - i] * half[max + n - i];
            energy[i] = Math.max(0, yy);
        }
        float bestXy = xy;
        float bestYy = energy[t0];
        float g0 = gain(xy, xx, bestYy);
        float g = g0;
        int t = t0;
        for (int k = 2; k <= 15; k++) {
            int t1 = (2 * t0 + k) / (2 * k);
            if (t1 < min) {
                break;
            }
            int t1b = k == 2 ? (t1 + t0 > max ? t0 : t0 + t1) : (2 * SECOND_CHECK[k] * t0 + k) / (2 * k);
            xy = .5f * (product(half, max, half, max - t1, n) + product(half, max, half, max - t1b, n));
            yy = .5f * (energy[t1] + energy[t1b]);
            float g1 = gain(xy, xx, yy);
            int away = Math.abs(t1 - previous);
            float bonus = away <= 1 ? lastGain : away <= 2 && 5 * k * k < t0 ? .5f * lastGain : 0;
            float needed = t1 < 3 * min ? Math.max(.4f, .85f * g0 - bonus)
                    : Math.max(.3f, .7f * g0 - bonus);
            if (g1 > needed) {
                bestXy = xy;
                bestYy = yy;
                t = t1;
                g = g1;
            }
        }
        bestXy = Math.max(0, bestXy);
        float strength = bestYy <= bestXy ? 1 : bestXy / (bestYy + 1);
        int offset = lean(product(half, max, half, max - (t - 1), n), product(half, max, half, max - t, n), product(half, max, half, max - (t + 1), n));
        lastGain = Math.min(strength, g);
        lastPeriod = Math.max(MIN, 2 * t + offset);
        return lastPeriod;
    }

    private static float gain(float xy, float xx, float yy) {
        return (float) (xy / Math.sqrt(1 + xx * yy));
    }

    private static float product(float[] a, int from, float[] b, int at, int n) {
        // Four sums side by side: a single one could not be vectorised without changing the result.
        float s0 = 0;
        float s1 = 0;
        float s2 = 0;
        float s3 = 0;
        for (int i = 0; i < n; i += 4) {
            s0 += a[from + i] * b[at + i];
            s1 += a[from + i + 1] * b[at + i + 1];
            s2 += a[from + i + 2] * b[at + i + 2];
            s3 += a[from + i + 3] * b[at + i + 3];
        }
        return s0 + s1 + s2 + s3;
    }
}
