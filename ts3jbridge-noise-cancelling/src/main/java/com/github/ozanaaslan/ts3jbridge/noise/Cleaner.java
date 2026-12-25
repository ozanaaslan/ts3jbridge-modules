package com.github.ozanaaslan.ts3jbridge.noise;

import com.github.ozanaaslan.ts3jbridge.api.audio.AudioBlock;
import com.github.ozanaaslan.ts3jbridge.api.audio.AudioEffect;
import java.util.function.BooleanSupplier;
import java.util.function.DoubleSupplier;
import java.util.function.Supplier;

/**
 * The effect for one stream of sound: cuts it into frames for the {@link Engine}, leaves some of the
 * background if wanted, and fades when it is switched on or off or gets another engine. Does nothing
 * while it is off.
 */
final class Cleaner implements AudioEffect {

    /** A change between the original and the cleaned sound takes 20 ms. */
    private static final float FADE_STEP = 1f / 960;

    private final Supplier<? extends Supplier<Engine>> choice;
    private final BooleanSupplier on;
    private final DoubleSupplier remaining;
    private Channel[] channels = {};
    /** What made the engines in {@link #channels}. */
    private Supplier<Engine> current;

    /**
     * @param choice    what makes the engines; may give something else later
     * @param remaining how much of the noise stays, from 0 (none) to 1
     */
    Cleaner(Supplier<? extends Supplier<Engine>> choice, BooleanSupplier on, DoubleSupplier remaining) {
        this.choice = choice;
        this.on = on;
        this.remaining = remaining;
    }

    @Override
    public void process(AudioBlock block) {
        boolean active = on.getAsBoolean();
        Supplier<Engine> wanted = choice.get();
        int count = block.channels();
        if (!active && channels.length == 0) {
            return;
        }
        if (channels.length != count) {
            current = wanted;
            channels = new Channel[count];
            for (int c = 0; c < count; c++) {
                channels[c] = new Channel(current.get());
            }
        }
        active &= current == wanted; // another engine: first fade out this one
        float rest = (float) remaining.getAsDouble();
        for (int c = 0; c < count; c++) {
            channels[c].process(block.samples(), c, count, active, rest);
        }
        if (!active && channels[0].mix == 0) {
            channels = new Channel[0]; // faded out: forget everything, start afresh next time
        }
    }

    private static final class Channel {
        private final Engine engine;
        private final float[] frame = new float[Engine.FRAME];
        private final float[] original;
        private int originalAt;
        private int filled;
        private float[] ready = new float[4 * Engine.FRAME];
        private int readyCount;
        /** Samples until the engine has seen enough to be heard. */
        private int warmUp;
        private float mix;

        Channel(Engine engine) {
            this.engine = engine;
            original = new float[engine.delay()];
            warmUp = engine.delay() + 2 * Engine.FRAME;
        }

        void process(short[] samples, int first, int step, boolean active, float rest) {
            int count = samples.length / step;
            int need = readyCount + count + 2 * Engine.FRAME;
            if (ready.length < need) {
                ready = java.util.Arrays.copyOf(ready, need);
            }
            for (int i = 0; i < count; i++) {
                frame[filled++] = samples[first + i * step];
                if (filled == Engine.FRAME) {
                    filled = 0;
                    cleanFrame(rest);
                }
            }
            if (count > readyCount) { // blocks that do not fit the frames: once stay behind by a whole frame, that is always enough
                System.arraycopy(ready, 0, ready, Engine.FRAME, readyCount);
                java.util.Arrays.fill(ready, 0, Engine.FRAME, 0);
                readyCount += Engine.FRAME;
                warmUp += Engine.FRAME;
            }
            for (int i = 0; i < count; i++) {
                if (warmUp > 0) {
                    warmUp--;
                } else {
                    mix = active ? Math.min(1, mix + FADE_STEP) : Math.max(0, mix - FADE_STEP);
                }
                int at = first + i * step;
                samples[at] = AudioBlock.clip(samples[at] * (1 - mix) + ready[i] * mix);
            }
            readyCount -= count;
            System.arraycopy(ready, count, ready, 0, readyCount);
        }

        private void cleanFrame(float rest) {
            for (int i = 0; i < Engine.FRAME; i++) { // swap in the original of the frame that comes out now
                float now = frame[i];
                ready[readyCount + i] = original[originalAt];
                original[originalAt] = now;
                originalAt = (originalAt + 1) % original.length;
            }
            engine.process(frame);
            for (int i = 0; i < Engine.FRAME; i++) {
                ready[readyCount + i] = ready[readyCount + i] * rest + frame[i] * (1 - rest);
            }
            readyCount += Engine.FRAME;
        }
    }
}
