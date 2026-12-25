package com.github.ozanaaslan.ts3jbridge.noise;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import org.junit.jupiter.api.Test;

class DeepFilterNetworkTest {

    /**
     * deepfilternet-expected.bin: 45 frames of features from a noisy voice, each followed by what the
     * original ONNX model makes of them, computed operator by operator with a separate program.
     */
    @Test
    void computesLikeTheOriginal() throws Exception {
        FloatBuffer data;
        try (InputStream in = getClass().getResourceAsStream("/deepfilternet-expected.bin")) {
            data = ByteBuffer.wrap(in.readAllBytes()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
        }
        DeepFilterNetwork network = DeepFilterNetwork.shared();
        DeepFilterNetwork.State state = new DeepFilterNetwork.State();
        float[] erb = new float[DeepFilterNetwork.BANDS];
        float[] re = new float[DeepFilterNetwork.FINE];
        float[] im = new float[DeepFilterNetwork.FINE];
        for (int frame = 0; frame < 45; frame++) {
            data.get(erb).get(re).get(im);
            assertEquals(data.get(), network.encode(state, erb, re, im), 0.1, "voice above noise");
            network.gains(state);
            for (float gain : state.gains) {
                assertEquals(data.get(), gain, 0.005, "gain in frame " + frame);
            }
            network.coefficients(state);
            for (float c : state.coefficients) {
                assertEquals(data.get(), c, 0.005, "coefficient in frame " + frame);
            }
        }
        assertFalse(data.hasRemaining());
    }
}
