package com.github.ozanaaslan.ts3jbridge.noise;

/** Complex Fourier transform of a fixed length whose prime factors are small. Not scaled. */
final class Fft {

    private final int size;
    private final int[] factors;
    private final float[] cos;
    private final float[] sin;
    private final float[] partRe = new float[8];
    private final float[] partIm = new float[8];

    /** @param factors their product is the length; each at most 8 */
    Fft(int... factors) {
        this.factors = factors;
        int n = 1;
        for (int f : factors) {
            n *= f;
        }
        size = n;
        cos = new float[n];
        sin = new float[n];
        for (int i = 0; i < n; i++) {
            cos[i] = (float) Math.cos(2 * Math.PI * i / n);
            sin[i] = (float) -Math.sin(2 * Math.PI * i / n);
        }
    }

    void transform(float[] re, float[] im, float[] outRe, float[] outIm) {
        step(re, im, 0, 1, outRe, outIm, 0, size, 0);
    }

    /** Transforms every {@code stride}-th input value into {@code n} neighbouring output values. */
    private void step(float[] re, float[] im, int from, int stride, float[] outRe, float[] outIm, int to, int n, int level) {
        if (n == 1) {
            outRe[to] = re[from];
            outIm[to] = im[from];
            return;
        }
        int radix = factors[level];
        int part = n / radix;
        for (int r = 0; r < radix; r++) {
            step(re, im, from + r * stride, stride * radix, outRe, outIm, to + r * part, part, level + 1);
        }
        if (radix == 4) {
            joinFour(outRe, outIm, to, part, stride);
            return;
        }
        for (int k = 0; k < part; k++) {
            for (int r = 0; r < radix; r++) {
                int at = to + r * part + k;
                int turn = r * k * stride;
                partRe[r] = outRe[at] * cos[turn] - outIm[at] * sin[turn];
                partIm[r] = outRe[at] * sin[turn] + outIm[at] * cos[turn];
            }
            for (int q = 0; q < radix; q++) {
                float sumRe = partRe[0];
                float sumIm = partIm[0];
                for (int r = 1; r < radix; r++) {
                    int turn = r * q % radix * (size / radix);
                    sumRe += partRe[r] * cos[turn] - partIm[r] * sin[turn];
                    sumIm += partRe[r] * sin[turn] + partIm[r] * cos[turn];
                }
                outRe[to + q * part + k] = sumRe;
                outIm[to + q * part + k] = sumIm;
            }
        }
    }

    /** The same for four parts, where the inner turns are only swaps and signs. */
    private void joinFour(float[] re, float[] im, int to, int part, int stride) {
        for (int k = 0; k < part; k++) {
            int i0 = to + k;
            int i1 = i0 + part;
            int i2 = i1 + part;
            int i3 = i2 + part;
            int t = k * stride;
            float re0 = re[i0];
            float im0 = im[i0];
            float re1 = re[i1] * cos[t] - im[i1] * sin[t];
            float im1 = re[i1] * sin[t] + im[i1] * cos[t];
            float re2 = re[i2] * cos[2 * t] - im[i2] * sin[2 * t];
            float im2 = re[i2] * sin[2 * t] + im[i2] * cos[2 * t];
            float re3 = re[i3] * cos[3 * t] - im[i3] * sin[3 * t];
            float im3 = re[i3] * sin[3 * t] + im[i3] * cos[3 * t];
            float evenRe = re0 + re2;
            float evenIm = im0 + im2;
            float oddRe = re1 + re3;
            float oddIm = im1 + im3;
            re[i0] = evenRe + oddRe;
            im[i0] = evenIm + oddIm;
            re[i2] = evenRe - oddRe;
            im[i2] = evenIm - oddIm;
            float r = re0 - re2;
            float i = im0 - im2;
            float turnedRe = im1 - im3;
            float turnedIm = re3 - re1;
            re[i1] = r + turnedRe;
            im[i1] = i + turnedIm;
            re[i3] = r - turnedRe;
            im[i3] = i - turnedIm;
        }
    }
}
