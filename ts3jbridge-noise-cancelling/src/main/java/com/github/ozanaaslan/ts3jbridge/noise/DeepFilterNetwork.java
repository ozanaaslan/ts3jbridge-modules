package com.github.ozanaaslan.ts3jbridge.noise;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import java.util.Arrays;

/**
 * The network of DeepFilterNet 3, frame by frame. The weights are shared, a {@link State} belongs to one voice.
 *
 * <p>Sound features lie as {@code [frequency][channel]} in one array: that way the inner loops always run over
 * 64 neighbouring values, which the JVM turns into vector instructions, and zeros can be skipped.
 */
final class DeepFilterNetwork {

    static final int BANDS = 32;
    /** Frequencies that get coefficients of their own. */
    static final int FINE = 96;
    static final int ORDER = 5;
    private static final int CH = 64;
    private static final int GRU = 256;
    private static final int EMB = 512;

    private static DeepFilterNetwork shared;

    // encoder
    private final float[] erb0; // [3 frames * 3 frequencies][64]
    private final float[] erb0Bias;
    private final Separable erb1;
    private final Separable erb2;
    private final Separable erb3;
    private final float[] fine0;
    private final Mix fine0Mix;
    private final Separable fine1;
    private final Grouped fineToEmb;
    private final Grouped encIn;
    private final Gru encGru;
    private final Grouped encOut;
    private final float[] snr;
    private final float snrBias;
    // decoder for the gains
    private final Grouped erbIn;
    private final Gru erbGru1;
    private final Gru erbGru2;
    private final Grouped erbOut;
    private final float[][] path = new float[4][]; // factors for e3, e2, e1, e0
    private final float[][] pathBias = new float[4][];
    private final Separable up3;
    private final Separable up2;
    private final Separable up1;
    private final float[] gainOut;
    private final float gainBias;
    // decoder for the coefficients
    private final Grouped fineIn;
    private final Gru fineGru1;
    private final Gru fineGru2;
    private final Grouped fineSkip;
    private final Grouped fineOut;
    private final float[] time; // [5 frames][32 channels][10], two groups
    private final float[] timeMix;
    private final float[] timeBias;

    static synchronized DeepFilterNetwork shared() {
        if (shared == null) {
            shared = new DeepFilterNetwork();
        }
        return shared;
    }

    /** What the network remembers of one voice, and its working memory. */
    static final class State {
        /** Results of the last run. */
        final float[] gains = new float[BANDS];
        /** {@code [frequency][step][real, imaginary]}. */
        final float[] coefficients = new float[FINE * ORDER * 2];

        private final float[][] erbPast = new float[3][BANDS + 2];
        private final float[][] fineRePast = new float[3][FINE + 2];
        private final float[][] fineImPast = new float[3][FINE + 2];
        private final float[][] c0Past = new float[ORDER][CH * FINE]; // [channel][frequency]
        private final float[] encMemory = new float[GRU];
        private final float[] erbMemory1 = new float[GRU];
        private final float[] erbMemory2 = new float[GRU];
        private final float[] fineMemory1 = new float[GRU];
        private final float[] fineMemory2 = new float[GRU];

        private final float[] e0 = new float[CH * BANDS];
        private final float[] e1 = new float[CH * BANDS / 2];
        private final float[] e2 = new float[CH * BANDS / 4];
        private final float[] e3 = new float[CH * BANDS / 4];
        private final float[] c0 = new float[CH * FINE];
        private final float[] c1 = new float[CH * FINE / 2];
        private final float[] emb = new float[EMB];
        private final float[] emb2 = new float[EMB];
        private final float[] small = new float[GRU];
        private final float[] skip = new float[GRU];
        private final float[] up = new float[CH * BANDS];
        private final float[] up2 = new float[CH * BANDS];
        private final float[] temp = new float[CH * FINE];
        private final float[] gates = new float[3 * GRU];
        private final float[] gates2 = new float[3 * GRU];
        private final float[] pathway = new float[2 * ORDER * FINE]; // [output][frequency]
    }

    /** Takes in one frame and returns how far the voice is above the noise, in decibels. */
    float encode(State s, float[] erb, float[] fineRe, float[] fineIm) {
        push(s.erbPast, erb);
        push(s.fineRePast, fineRe);
        push(s.fineImPast, fineIm);

        Arrays.fill(s.e0, 0);
        input(erb0, s.erbPast, s.e0, BANDS, 0, CH);
        addAndCut(s.e0, erb0Bias);
        erb1.run(s.e0, s.e1, s.temp);
        erb2.run(s.e1, s.e2, s.temp);
        erb3.run(s.e2, s.e3, s.temp);

        Arrays.fill(s.temp, 0);
        input(fine0, s.fineRePast, s.temp, FINE, 0, CH / 2);
        input(fine0, s.fineImPast, s.temp, FINE, CH / 2, CH);
        fine0Mix.run(s.temp, s.c0, FINE);
        float[] oldest = s.c0Past[0];
        System.arraycopy(s.c0Past, 1, s.c0Past, 0, ORDER - 1);
        s.c0Past[ORDER - 1] = oldest;
        for (int f = 0; f < FINE; f++) {
            for (int c = 0; c < CH; c++) {
                oldest[c * FINE + f] = s.c0[f * CH + c];
            }
        }
        fine1.run(s.c0, s.c1, s.temp);
        fineToEmb.run(s.c1, s.emb);
        for (int i = 0; i < EMB; i++) {
            s.emb[i] = Math.max(0, s.emb[i]) + s.e3[i];
        }
        encIn.run(s.emb, s.small);
        cut(s.small);
        encGru.run(s.small, s.encMemory, s.gates, s.gates2);
        encOut.run(s.encMemory, s.emb);
        cut(s.emb);
        float sum = snrBias;
        for (int i = 0; i < EMB; i++) {
            sum += snr[i] * s.emb[i];
        }
        return 50 * sigmoid(sum) - 15;
    }

    /** After {@link #encode}: how much of every band to keep. */
    void gains(State s) {
        erbIn.run(s.emb, s.small);
        cut(s.small);
        erbGru1.run(s.small, s.erbMemory1, s.gates, s.gates2);
        erbGru2.run(s.erbMemory1, s.erbMemory2, s.gates, s.gates2);
        erbOut.run(s.erbMemory2, s.emb2);
        cut(s.emb2);
        addPath(0, s.e3, s.emb2, 8);
        up3.run(s.emb2, s.up, s.temp);
        addPath(1, s.e2, s.up, 8);
        up2.run(s.up, s.up2, s.temp);
        addPath(2, s.e1, s.up2, 16);
        up1.run(s.up2, s.up, s.temp);
        addPath(3, s.e0, s.up, BANDS);
        for (int f = 0; f < BANDS; f++) {
            float sum = gainBias;
            for (int k = Math.max(0, 1 - f); k < Math.min(3, BANDS + 1 - f); k++) {
                for (int c = 0; c < CH; c++) {
                    sum += gainOut[k * CH + c] * s.up[(f + k - 1) * CH + c];
                }
            }
            s.gains[f] = sigmoid(sum);
        }
    }

    /** After {@link #encode}: how to put the low frequencies together from the last five frames. */
    void coefficients(State s) {
        fineIn.run(s.emb, s.small);
        cut(s.small);
        fineGru1.run(s.small, s.fineMemory1, s.gates, s.gates2);
        fineGru2.run(s.fineMemory1, s.fineMemory2, s.gates, s.gates2);
        fineSkip.run(s.emb, s.skip);
        for (int i = 0; i < GRU; i++) {
            s.skip[i] += s.fineMemory2[i];
        }
        fineOut.run(s.skip, s.coefficients);

        Arrays.fill(s.pathway, 0);
        for (int out = 0; out < 2 * ORDER; out++) {
            int group = out < ORDER ? 0 : CH / 2;
            for (int t = 0; t < ORDER; t++) {
                for (int c = 0; c < CH / 2; c += 4) {
                    int w = (out * CH / 2 + c) * ORDER + t;
                    addFour(s.c0Past[t], (group + c) * FINE, FINE, time[w], time[w + ORDER], time[w + 2 * ORDER], time[w + 3 * ORDER],
                            s.pathway, out * FINE, FINE);
                }
            }
        }
        for (int out = 0; out < 2 * ORDER; out++) {
            for (int f = 0; f < FINE; f++) {
                float sum = timeBias[out];
                for (int i = 0; i < 2 * ORDER; i++) {
                    sum += timeMix[out * 2 * ORDER + i] * s.pathway[i * FINE + f];
                }
                int at = f * 2 * ORDER + out;
                s.coefficients[at] = tanh(s.coefficients[at]) + Math.max(0, sum);
            }
        }
    }

    // ---- layers

    /** A frame with a zero at both ends becomes the newest of three. */
    private static void push(float[][] past, float[] frame) {
        float[] oldest = past[0];
        past[0] = past[1];
        past[1] = past[2];
        past[2] = oldest;
        System.arraycopy(frame, 0, oldest, 1, oldest.length - 2);
    }

    private static void input(float[] weights, float[][] past, float[] out, int bins, int from, int to) {
        for (int t = 0; t < 3; t++) {
            for (int k = 0; k < 3; k++) {
                int w = (t * 3 + k) * CH;
                for (int f = 0; f < bins; f++) {
                    float x = past[t][f + k];
                    int o = f * CH;
                    for (int c = from; c < to; c++) {
                        out[o + c] += weights[w + c] * x;
                    }
                }
            }
        }
    }

    private void addPath(int which, float[] in, float[] to, int bins) {
        float[] w = path[which];
        float[] b = pathBias[which];
        for (int f = 0; f < bins; f++) {
            int at = f * CH;
            for (int c = 0; c < CH; c++) {
                to[at + c] += Math.max(0, in[at + c] * w[c] + b[c]);
            }
        }
    }

    private static void addAndCut(float[] values, float[] bias) {
        for (int at = 0; at < values.length; at += CH) {
            for (int c = 0; c < CH; c++) {
                values[at + c] = Math.max(0, values[at + c] + bias[c]);
            }
        }
    }

    private static void cut(float[] values) {
        for (int i = 0; i < values.length; i++) {
            values[i] = Math.max(0, values[i]);
        }
    }

    /** {@code out += w[0]*x0 + w[1]*x1 + ...} for four neighbouring rows of weights. */
    private static void addFour(float[] w, int at, int row, float x0, float x1, float x2, float x3, float[] out, int to, int n) {
        if (x0 == 0 && x1 == 0 && x2 == 0 && x3 == 0) {
            return;
        }
        int b = at + row;
        int c = b + row;
        int d = c + row;
        for (int i = 0; i < n; i++) {
            out[to + i] += w[at + i] * x0 + w[b + i] * x1 + w[c + i] * x2 + w[d + i] * x3;
        }
    }

    private static float sigmoid(float x) {
        return (float) (1 / (1 + Math.exp(-x)));
    }

    private static float tanh(float x) {
        double e = Math.exp(2 * Math.max(-20, Math.min(20, x)));
        return (float) ((e - 1) / (e + 1));
    }

    /** Mixes the 64 channels of every frequency; then nothing below zero. */
    private record Mix(float[] weights, float[] bias) {
        void run(float[] in, float[] out, int bins) {
            for (int f = 0; f < bins; f++) {
                int at = f * CH;
                System.arraycopy(bias, 0, out, at, CH);
                for (int i = 0; i < CH; i += 4) {
                    addFour(weights, i * CH, CH, in[at + i], in[at + i + 1], in[at + i + 2], in[at + i + 3], out, at, CH);
                }
                for (int c = 0; c < CH; c++) {
                    out[at + c] = Math.max(0, out[at + c]);
                }
            }
        }
    }

    /** Three neighbouring frequencies within each channel, then a {@link Mix}. */
    private record Separable(float[] weights, Mix mix, int binsIn, int binsOut) {
        void run(float[] in, float[] out, float[] temp) {
            Arrays.fill(temp, 0, binsOut * CH, 0);
            int down = Math.max(1, binsIn / binsOut);
            int up = Math.max(1, binsOut / binsIn);
            for (int f = 0; f < Math.min(binsIn, binsOut); f++) {
                for (int k = 0; k < 3; k++) {
                    int from = up > 1 ? f : f * down + k - 1;
                    int to = up > 1 ? f * up + k - 1 : f;
                    if (from < 0 || from >= binsIn || to < 0 || to >= binsOut) {
                        continue;
                    }
                    for (int c = 0; c < CH; c++) {
                        temp[to * CH + c] += in[from * CH + c] * weights[k * CH + c];
                    }
                }
            }
            mix.run(temp, out, binsOut);
        }
    }

    /** Several small matrices, each for its part of the values. */
    private record Grouped(float[] weights, int groups, int in, int out) {
        void run(float[] x, float[] y) {
            Arrays.fill(y, 0, groups * out, 0);
            for (int g = 0; g < groups; g++) {
                for (int i = 0; i < in; i += 4) {
                    int at = g * in + i;
                    addFour(weights, at * out, out, x[at], x[at + 1], x[at + 2], x[at + 3], y, g * out, out);
                }
            }
        }
    }

    /** @param input like {@code recurrent}: a row of 3 * 256 weights per value (update, reset, new) */
    private record Gru(float[] input, float[] recurrent, float[] bias) {
        void run(float[] x, float[] h, float[] gates, float[] gates2) {
            System.arraycopy(bias, 0, gates, 0, 3 * GRU);
            for (int i = 0; i < GRU; i += 4) {
                addFour(input, i * 3 * GRU, 3 * GRU, x[i], x[i + 1], x[i + 2], x[i + 3], gates, 0, 3 * GRU);
            }
            // the reset gate acts on the finished product, so all three can be computed together, apart from its bias
            float[] past = gates2;
            System.arraycopy(bias, 3 * GRU, past, 0, 3 * GRU);
            for (int i = 0; i < GRU; i += 4) {
                addFour(recurrent, i * 3 * GRU, 3 * GRU, h[i], h[i + 1], h[i + 2], h[i + 3], past, 0, 3 * GRU);
            }
            for (int i = 0; i < GRU; i++) {
                float keep = sigmoid(gates[i] + past[i]);
                float reset = sigmoid(gates[GRU + i] + past[GRU + i]);
                float fresh = tanh(gates[2 * GRU + i] + reset * past[2 * GRU + i]);
                h[i] = keep * h[i] + (1 - keep) * fresh;
            }
        }
    }

    // ---- loading: the values follow each other in the order of tools/ExportDeepFilterNet.java

    private DeepFilterNetwork() {
        byte[] raw;
        try (InputStream in = DeepFilterNetwork.class.getResourceAsStream("/deepfilternet/weights.bin")) {
            raw = in.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        ShortBuffer all = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
        erb0 = read(all, 9 * CH);
        erb0Bias = read(all, CH);
        erb1 = separable(all, 32, 16);
        erb2 = separable(all, 16, 8);
        erb3 = separable(all, 8, 8);
        fine0 = read(all, 9 * CH);
        fine0Mix = mix(all);
        fine1 = separable(all, 96, 48);
        fineToEmb = grouped(all, 32, 96, 16);
        encIn = grouped(all, 16, 32, 16);
        encGru = gru(all);
        encOut = grouped(all, 16, 16, 32);
        snr = read(all, EMB);
        snrBias = read(all, 1)[0];
        erbIn = grouped(all, 16, 32, 16);
        erbGru1 = gru(all);
        erbGru2 = gru(all);
        erbOut = grouped(all, 16, 16, 32);
        for (int i = 0; i < 4; i++) {
            path[i] = read(all, CH);
            pathBias[i] = read(all, CH);
        }
        up3 = separable(all, 8, 8);
        up2 = separable(all, 8, 16);
        up1 = separable(all, 16, 32);
        gainOut = read(all, 3 * CH);
        gainBias = read(all, 1)[0];
        fineIn = grouped(all, 8, 64, 32);
        fineGru1 = gru(all);
        fineGru2 = gru(all);
        fineSkip = grouped(all, 16, 32, 16);
        fineOut = grouped(all, 16, 16, 60);
        time = read(all, 2 * ORDER * CH / 2 * ORDER);
        timeMix = read(all, 4 * ORDER * ORDER);
        timeBias = read(all, 2 * ORDER);
        if (all.hasRemaining()) {
            throw new IllegalStateException("weights.bin does not fit this network");
        }
    }

    private static float[] read(ShortBuffer from, int n) {
        float[] values = new float[n];
        for (int i = 0; i < n; i++) {
            values[i] = Float.float16ToFloat(from.get());
        }
        return values;
    }

    private static Mix mix(ShortBuffer from) {
        return new Mix(read(from, CH * CH), read(from, CH));
    }

    private static Separable separable(ShortBuffer from, int binsIn, int binsOut) {
        return new Separable(read(from, 3 * CH), mix(from), binsIn, binsOut);
    }

    private static Grouped grouped(ShortBuffer from, int groups, int in, int out) {
        return new Grouped(read(from, groups * in * out), groups, in, out);
    }

    private static Gru gru(ShortBuffer from) {
        return new Gru(read(from, 3 * GRU * GRU), read(from, 3 * GRU * GRU), read(from, 6 * GRU));
    }
}
