package com.github.ozanaaslan.ts3jbridge.noise;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import org.junit.jupiter.api.Test;

class RnNoiseTest {

    /** expected.raw is what the original (C, version 0.2) makes of {@link TestSound#voiceInNoise}. */
    @Test
    void soundsLikeTheOriginal() throws Exception {
        ShortBuffer expected;
        try (InputStream in = getClass().getResourceAsStream("/expected.raw")) {
            expected = ByteBuffer.wrap(in.readAllBytes()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
        }
        short[] sound = TestSound.voiceInNoise();
        assertEquals(sound.length, expected.remaining());
        RnNoise engine = new RnNoise();
        float[] frame = new float[Engine.FRAME];
        double difference = 0;
        double total = 0;
        for (int at = 0; at < sound.length; at += frame.length) {
            for (int i = 0; i < frame.length; i++) {
                frame[i] = sound[at + i];
            }
            engine.process(frame);
            for (float f : frame) {
                double e = expected.get();
                difference += (e - f) * (e - f);
                total += e * e;
            }
        }
        double decibels = 10 * Math.log10(total / difference);
        assertTrue(decibels > 45, "only " + decibels + " dB between sound and difference");
    }
}
