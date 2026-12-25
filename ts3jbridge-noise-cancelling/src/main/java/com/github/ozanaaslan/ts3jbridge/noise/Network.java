package com.github.ozanaaslan.ts3jbridge.noise;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/** RNNoise's trained network. The weights are shared, each {@link State} belongs to one voice. */
final class Network {

    static final int INPUTS = 65;
    static final int BANDS = 32;
    private static final int SMALL = 128;
    private static final int WIDE = 384;

    private static Network shared;

    private final FloatLayer conv1;
    private final IntLayer conv2;
    private final Gru[] grus = new Gru[3];
    private final FloatLayer gains;
    private final FloatLayer voice;

    static synchronized Network shared() {
        if (shared == null) {
            try (InputStream in = Network.class.getResourceAsStream("/rnnoise/weights.bin")) {
                if (in == null) {
                    throw new IllegalStateException("rnnoise/weights.bin is missing");
                }
                shared = new Network(tables(in.readAllBytes()));
            } catch (IOException e) {
                throw new IllegalStateException("Cannot read rnnoise/weights.bin", e);
            }
        }
        return shared;
    }

    private Network(Map<String, ByteBuffer> t) {
        conv1 = new FloatLayer(t, "conv1", 3 * INPUTS, SMALL);
        conv2 = new IntLayer(t, "conv2", WIDE, WIDE);
        for (int i = 0; i < grus.length; i++) {
            grus[i] = new Gru(t, "gru" + (i + 1));
        }
        gains = new FloatLayer(t, "dense_out", WIDE, BANDS);
        voice = new FloatLayer(t, "vad_dense", WIDE, 1);
    }

    /** Entries of: name, 0, type byte, size in bytes, data (little endian). */
    private static Map<String, ByteBuffer> tables(byte[] file) {
        Map<String, ByteBuffer> tables = new HashMap<>();
        ByteBuffer in = ByteBuffer.wrap(file).order(ByteOrder.LITTLE_ENDIAN);
        while (in.hasRemaining()) {
            int start = in.position();
            while (in.get() != 0) { }
            String name = new String(file, start, in.position() - 1 - start, StandardCharsets.US_ASCII);
            in.get();
            int size = in.getInt();
            tables.put(name, in.slice(in.position(), size).order(ByteOrder.LITTLE_ENDIAN));
            in.position(in.position() + size);
        }
        return tables;
    }

    private static float[] floats(Map<String, ByteBuffer> tables, String name, int count) {
        ByteBuffer b = tables.get(name);
        if (b == null || b.remaining() != count * 4) {
            throw new IllegalStateException("Unexpected weights: " + name);
        }
        float[] out = new float[count];
        b.asFloatBuffer().get(out);
        return out;
    }

    /** What the network remembers of one voice. */
    static final class State {
        private final float[] in1 = new float[3 * INPUTS];
        private final float[] out1 = new float[SMALL];
        private final float[] in2 = new float[WIDE];
        private final float[] out2 = new float[WIDE];
        private final float[][] memory = new float[3][WIDE];
        private final float[] fromInput = new float[3 * WIDE];
        private final float[] fromMemory = new float[3 * WIDE];
        private final int[] rounded = new int[WIDE];
        private final int[] picked = new int[WIDE];
        private final float[] voice = new float[1];
    }

    /** Fills {@code out} with a gain from 0 to 1 per band and returns how likely this is speech. */
    float run(State s, float[] features, float[] out) {
        // Both convolutions look at the present and the last two frames.
        System.arraycopy(s.in1, INPUTS, s.in1, 0, 2 * INPUTS);
        System.arraycopy(features, 0, s.in1, 2 * INPUTS, INPUTS);
        conv1.run(s.in1, s.out1);
        tanh(s.out1, 0, SMALL);
        System.arraycopy(s.in2, SMALL, s.in2, 0, 2 * SMALL);
        System.arraycopy(s.out1, 0, s.in2, 2 * SMALL, SMALL);
        conv2.run(s.in2, s.out2, s);
        tanh(s.out2, 0, WIDE);
        float[] in = s.out2;
        for (int i = 0; i < grus.length; i++) {
            grus[i].run(in, s.memory[i], s);
            in = s.memory[i];
        }
        gains.run(in, out);
        sigmoid(out, BANDS);
        voice.run(in, s.voice);
        sigmoid(s.voice, 1);
        return s.voice[0];
    }

    private static final class FloatLayer {
        private final float[] weights;
        private final float[] bias;

        FloatLayer(Map<String, ByteBuffer> t, String name, int inputs, int outputs) {
            weights = floats(t, name + "_weights_float", inputs * outputs);
            bias = floats(t, name + "_bias", outputs);
        }

        void run(float[] in, float[] out) {
            int n = bias.length;
            System.arraycopy(bias, 0, out, 0, n);
            for (int i = 0; i < in.length; i++) {
                float x = in[i];
                int at = i * n;
                for (int o = 0; o < n; o++) {
                    out[o] += weights[at + o] * x;
                }
            }
        }
    }

    /**
     * Weights of 8 bits. Eight outputs at a time use the same inputs, in groups of four; all other weights
     * are zero. Stored here output by output and as int, because that is what the JVM turns into vector
     * instructions (three times as fast as short or byte).
     */
    private static final class IntLayer {
        private final int[] weights;
        private final int[][] inputs;
        private final float[] scale;
        private final float[] bias;

        IntLayer(Map<String, ByteBuffer> t, String name, int inputCount, int outputs) {
            scale = floats(t, name + "_scale", outputs);
            bias = floats(t, name + "_bias", outputs);
            ByteBuffer raw = t.get(name + "_weights_int8");
            ByteBuffer index = t.get(name + "_weights_idx");
            weights = new int[raw.remaining()];
            inputs = new int[outputs / 8][];
            int at = 0;
            for (int g = 0; g < inputs.length; g++) {
                int[] used = new int[index == null ? inputCount / 4 : index.getInt()];
                for (int i = 0; i < used.length; i++) {
                    used[i] = index == null ? 4 * i : index.getInt();
                }
                inputs[g] = used;
                for (int i = 0; i < used.length; i++) {
                    for (int row = 0; row < 8; row++) {
                        for (int k = 0; k < 4; k++) {
                            weights[at + row * used.length * 4 + i * 4 + k] = raw.get();
                        }
                    }
                }
                at += used.length * 32;
            }
        }

        void run(float[] in, float[] out, State s) {
            int[] x = s.rounded;
            int[] picked = s.picked;
            for (int i = 0; i < in.length; i++) {
                x[i] = (int) Math.floor(.5f + 127 * in[i]);
            }
            int at = 0;
            for (int g = 0; g < inputs.length; g++) {
                int[] used = inputs[g];
                for (int i = 0; i < used.length; i++) {
                    int from = used[i];
                    picked[4 * i] = x[from];
                    picked[4 * i + 1] = x[from + 1];
                    picked[4 * i + 2] = x[from + 2];
                    picked[4 * i + 3] = x[from + 3];
                }
                int n = used.length * 4;
                for (int o = 8 * g; o < 8 * g + 8; o++) {
                    out[o] = sum(weights, at, picked, n) * scale[o] + bias[o];
                    at += n;
                }
            }
        }

        private static int sum(int[] weights, int at, int[] in, int n) {
            int sum = 0;
            for (int i = 0; i < n; i++) {
                sum += weights[at + i] * in[i];
            }
            return sum;
        }
    }

    /** A gated recurrent unit: decides what to keep of its memory and what to take from the input. */
    private static final class Gru {
        private final IntLayer input;
        private final IntLayer recurrent;
        private final float[] diagonal;

        Gru(Map<String, ByteBuffer> t, String name) {
            input = new IntLayer(t, name + "_input", WIDE, 3 * WIDE);
            recurrent = new IntLayer(t, name + "_recurrent", WIDE, 3 * WIDE);
            diagonal = floats(t, name + "_recurrent_weights_diag", 3 * WIDE);
        }

        void run(float[] in, float[] memory, State s) {
            float[] a = s.fromInput;
            float[] b = s.fromMemory;
            input.run(in, a, s);
            recurrent.run(memory, b, s);
            for (int i = 0; i < WIDE; i++) {
                b[i] += diagonal[i] * memory[i];
                b[i + WIDE] += diagonal[i + WIDE] * memory[i];
                b[i + 2 * WIDE] += diagonal[i + 2 * WIDE] * memory[i];
            }
            for (int i = 0; i < 2 * WIDE; i++) {
                a[i] += b[i];
            }
            sigmoid(a, 2 * WIDE);
            for (int i = 0; i < WIDE; i++) {
                a[i + 2 * WIDE] += b[i + 2 * WIDE] * a[i + WIDE];
            }
            tanh(a, 2 * WIDE, WIDE);
            for (int i = 0; i < WIDE; i++) {
                memory[i] = a[i] * memory[i] + (1 - a[i]) * a[i + 2 * WIDE];
            }
        }
    }

    // The approximations the network was made for.

    private static void tanh(float[] v, int from, int count) {
        for (int i = from; i < from + count; i++) {
            v[i] = tanh(v[i]);
        }
    }

    private static void sigmoid(float[] v, int count) {
        for (int i = 0; i < count; i++) {
            v[i] = .5f + .5f * tanh(.5f * v[i]);
        }
    }

    private static float tanh(float x) {
        float x2 = x * x;
        float num = ((0.60863042f * x2 + 96.39235687f) * x2 + 952.52801514f) * x;
        float den = (11.88600922f * x2 + 413.36801147f) * x2 + 952.72399902f;
        return Math.max(-1f, Math.min(1f, num / den));
    }
}
