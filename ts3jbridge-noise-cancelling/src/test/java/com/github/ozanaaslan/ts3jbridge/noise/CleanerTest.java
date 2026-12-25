package com.github.ozanaaslan.ts3jbridge.noise;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.ozanaaslan.ts3jbridge.api.audio.AudioBlock;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class CleanerTest {

    private boolean on = true;
    private Supplier<Engine> maker = () -> new Delay(2);

    /** An engine that only delays, so that everything around it can be checked exactly. */
    private static final class Delay implements Engine {
        private final ArrayDeque<float[]> memory = new ArrayDeque<>();

        Delay(int frames) {
            for (int i = 0; i < frames; i++) {
                memory.add(new float[FRAME]);
            }
        }

        @Override
        public int delay() {
            return memory.size() * FRAME;
        }

        @Override
        public void process(float[] samples) {
            memory.add(samples.clone());
            System.arraycopy(memory.remove(), 0, samples, 0, FRAME);
        }
    }

    private static short[] ramp(int n) {
        short[] s = new short[n];
        for (int i = 0; i < n; i++) {
            s[i] = (short) (i % 20000);
        }
        return s;
    }

    private static short[] run(Cleaner cleaner, short[] sound, int channels, int... blocks) {
        short[] out = sound.clone();
        for (int at = 0, b = 0; at < out.length; b++) {
            int n = Math.min(blocks[b % blocks.length] * channels, out.length - at);
            short[] block = Arrays.copyOfRange(out, at, at + n);
            cleaner.process(new AudioBlock(block, channels));
            System.arraycopy(block, 0, out, at, n);
            at += n;
        }
        return out;
    }

    /** The output must be the input, late by a constant number of samples. */
    private static int lateness(short[] in, short[] out, int step) {
        int from = out.length / 2 / step * step;
        for (int late = 0; late < 4000; late++) {
            boolean same = true;
            for (int i = from; i < out.length && same; i++) {
                same = out[i] == in[i - late * step];
            }
            if (same) {
                return late;
            }
        }
        throw new AssertionError("not the same sound");
    }

    @Test
    void keepsEverySampleForAnyBlockSize() {
        short[] in = ramp(48000);
        for (double rest : new double[] {0, 0.25}) {
            assertEquals(960, lateness(in, run(new Cleaner(() -> maker, () -> on, () -> rest), in, 1, 480), 1));
            assertEquals(960, lateness(in, run(new Cleaner(() -> maker, () -> on, () -> rest), in, 1, 960), 1));
            assertTrue(lateness(in, run(new Cleaner(() -> maker, () -> on, () -> rest), in, 1, 441), 1) <= 1440);
            assertTrue(lateness(in, run(new Cleaner(() -> maker, () -> on, () -> rest), in, 1, 100, 1200, 333), 1) <= 1440);
            assertEquals(960, lateness(in, run(new Cleaner(() -> maker, () -> on, () -> rest), in, 2, 480), 2));
        }
    }

    @Test
    void untouchedWhileOffAndWithoutClicksWhenSwitched() {
        short[] in = new short[48000];
        for (int i = 0; i < in.length; i++) {
            in[i] = (short) (8000 * Math.sin(2 * Math.PI * 100 * i / 48000)); // delay = 2 periods: no jump to be expected
        }
        on = false;
        Cleaner cleaner = new Cleaner(() -> maker, () -> on, () -> 0);
        assertArrayEquals(in, run(cleaner, in, 1, 480));
        for (boolean state : new boolean[] {true, false, true, false}) {
            on = state;
            short[] out = run(cleaner, in, 1, 480);
            for (int i = 1; i < out.length; i++) {
                assertTrue(Math.abs(out[i] - out[i - 1]) < 130, "click at " + i);
            }
        }
        assertArrayEquals(in, run(cleaner, in, 1, 480), "off again");
    }

    @Test
    void changesTheEngineWithoutClicks() {
        short[] in = new short[48000];
        for (int i = 0; i < in.length; i++) {
            in[i] = (short) (8000 * Math.sin(2 * Math.PI * 100 * i / 48000));
        }
        int[] made = new int[1];
        Supplier<Engine> other = () -> {
            made[0]++;
            return new Delay(3);
        };
        Cleaner cleaner = new Cleaner(() -> maker, () -> on, () -> 0);
        run(cleaner, in, 1, 480);
        maker = other;
        short[] out = run(cleaner, in, 1, 480);
        assertEquals(1, made[0]);
        for (int i = 1; i < out.length; i++) {
            assertTrue(Math.abs(out[i] - out[i - 1]) < 130, "click at " + i);
        }
        assertEquals(1440, lateness(ramp(48000), run(cleaner, ramp(48000), 1, 480), 1), "the new engine is heard");
    }

    @ParameterizedTest
    @EnumSource(EngineChoice.class)
    void removesNoiseAndKeepsTheVoice(EngineChoice engine) {
        short[] in = TestSound.voiceInNoise();
        short[] strong = run(new Cleaner(() -> engine, () -> on, () -> 0), in, 1, 480);
        short[] balanced = run(new Cleaner(() -> engine, () -> on, () -> 0.0625), in, 1, 480);
        double noise = TestSound.loudness(in, 9600, 24000);
        assertTrue(TestSound.loudness(strong, 9600, 24000) < noise / 30, "noise is gone");
        double left = TestSound.loudness(balanced, 9600, 24000) / noise;
        assertTrue(left > 0.04 && left < 0.08, "a sixteenth is left: " + left);
        double voice = TestSound.loudness(strong, 40000, 70000) / TestSound.loudness(in, 40000, 70000);
        // the artificial voice is only a hum; DeepFilterNet takes it for half a noise, unlike real speech
        assertTrue(voice > (engine == EngineChoice.RNNOISE ? 0.8 : 0.2) && voice < 1.1, "voice stays as loud: " + voice);
        double same = likeness(in, strong, engine.get().delay(), 30000, 66000);
        assertTrue(same > 0.95, "the same sound, late by delay(): " + same);
    }

    /** 1 if the sound is the same apart from its loudness, 0 if it has nothing in common. */
    private static double likeness(short[] in, short[] out, int late, int from, int to) {
        double both = 0;
        double a = 0;
        double b = 0;
        for (int i = from; i < to; i++) {
            both += (double) in[i] * out[i + late];
            a += (double) in[i] * in[i];
            b += (double) out[i + late] * out[i + late];
        }
        return both / Math.sqrt(a * b);
    }
}
