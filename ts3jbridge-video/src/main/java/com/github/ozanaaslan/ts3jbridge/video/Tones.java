package com.github.ozanaaslan.ts3jbridge.video;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

/** The short sounds when somebody begins or stops watching, and when a video ends. */
enum Tones {
    CAME(523, 784),
    WENT(659, 440),
    ENDED(587, 440, 294);

    private static final int RATE = 48000;
    private static final double STEP = 0.085; // seconds from one tone to the next

    private final double[] pitches;

    Tones(double... pitches) {
        this.pitches = pitches;
    }

    /**
     * What to play after a change, or null.
     *
     * @param videos what the user shares or watches
     * @param viewers who watches which of them
     * @param running all videos that still go on
     */
    static Tones pick(Set<Object> videosBefore, Set<Object> videos, Set<Object> viewersBefore, Set<Object> viewers, Set<?> running) {
        if (videosBefore.stream().anyMatch(v -> !videos.contains(v) && !running.contains(v))) {
            return ENDED;
        }
        if (viewers.stream().anyMatch(v -> !viewersBefore.contains(v))) {
            return CAME;
        }
        return viewersBefore.stream().anyMatch(v -> !viewers.contains(v)) ? WENT : null;
    }

    Path write(Path folder) throws IOException {
        Files.createDirectories(folder);
        return Files.write(folder.resolve(name().toLowerCase(java.util.Locale.ROOT) + ".wav"), wave());
    }

    byte[] wave() {
        int n = (int) (RATE * (STEP * pitches.length + 0.22));
        ByteBuffer b = ByteBuffer.allocate(44 + 2 * n).order(ByteOrder.LITTLE_ENDIAN);
        b.put(ascii("RIFF")).putInt(36 + 2 * n).put(ascii("WAVEfmt ")).putInt(16).putShort((short) 1).putShort((short) 1).putInt(RATE).putInt(2 * RATE)
                .putShort((short) 2).putShort((short) 16).put(ascii("data")).putInt(2 * n);
        for (int i = 0; i < n; i++) {
            double v = 0;
            for (int k = 0; k < pitches.length; k++) {
                double t = (double) i / RATE - k * STEP;
                if (t > 0) {
                    v += Math.sin(2 * Math.PI * pitches[k] * t) * Math.min(1, t / 0.005) * Math.exp(-t * 18);
                }
            }
            double end = Math.min(1, (n - i) / (RATE * 0.02));
            b.putShort((short) (v * end * 6000));
        }
        return b.array();
    }

    private static byte[] ascii(String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }
}
