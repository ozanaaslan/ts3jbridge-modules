package com.github.ozanaaslan.ts3jbridge.video;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.function.Consumer;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * A small picture of what somebody shares, for people who are not watching. About 20 kB. It is unpacked inside
 * TeamSpeak, so it has a format of its own that cannot do any harm: brightness of every point, then two colours
 * of every four, each as the difference to the point before.
 */
record Preview(int width, int height, byte[] points) {

    private static final int WIDEST = 224;
    private static final int HIGHEST = 126;

    static int size(int width, int height) {
        return width * height * 3 / 2;
    }

    byte[] pack() {
        byte[] plain = new byte[points.length];
        for (int i = 0; i < plain.length; i++) {
            plain[i] = (byte) (i == 0 ? points[0] : points[i] - points[i - 1]);
        }
        Deflater d = new Deflater(Deflater.BEST_COMPRESSION, true);
        try {
            d.setInput(plain);
            d.finish();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.write(width);
            out.write(height);
            byte[] part = new byte[8192];
            while (!d.finished()) {
                out.write(part, 0, d.deflate(part));
            }
            return out.toByteArray();
        } finally {
            d.end();
        }
    }

    /** Null if it is not one. */
    static Preview unpack(byte[] packed) {
        if (packed.length < 3 || packed.length > 100_000) {
            return null;
        }
        int w = packed[0] & 0xff;
        int h = packed[1] & 0xff;
        if (w < 2 || h < 2 || w % 2 != 0 || h % 2 != 0) {
            return null;
        }
        byte[] p = new byte[size(w, h)];
        Inflater i = new Inflater(true);
        try {
            i.setInput(packed, 2, packed.length - 2);
            int n = 0;
            while (n < p.length) {
                int more = i.inflate(p, n, p.length - n);
                if (more <= 0) {
                    return null;
                }
                n += more;
            }
        } catch (DataFormatException e) {
            return null;
        } finally {
            i.end();
        }
        for (int k = 1; k < p.length; k++) {
            p[k] += p[k - 1];
        }
        return new Preview(w, h, p);
    }

    BufferedImage image() {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        int blue = width * height;
        int red = blue + blue / 4;
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                double l = 1.164 * ((points[y * width + x] & 0xff) - 16);
                int c = y / 2 * (width / 2) + x / 2;
                int u = (points[blue + c] & 0xff) - 128;
                int v = (points[red + c] & 0xff) - 128;
                image.setRGB(x, y, byteOf(l + 1.596 * v) << 16 | byteOf(l - 0.392 * u - 0.813 * v) << 8 | byteOf(l + 2.017 * u));
            }
        }
        return image;
    }

    private static int byteOf(double v) {
        return (int) Math.max(0, Math.min(255, Math.round(v)));
    }

    /** Gets them from FFmpeg, which can only write one thing to its output. */
    static final class Reader implements Closeable {
        private final Consumer<Preview> to;
        final int width;
        final int height;
        private final ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());

        Reader(Source source, Consumer<Preview> to) throws IOException {
            this.to = to;
            double scale = Math.min(WIDEST / (double) source.width(), HIGHEST / (double) source.height());
            width = Math.max(2, (int) Math.round(source.width() * scale / 2) * 2);
            height = Math.max(2, (int) Math.round(source.height() * scale / 2) * 2);
            Sender.thread("video-preview", () -> {
                while (!server.isClosed()) {
                    try (Socket s = server.accept(); InputStream in = s.getInputStream()) {
                        byte[] p;
                        while ((p = in.readNBytes(size(width, height))).length == size(width, height)) {
                            to.accept(new Preview(width, height, p));
                        }
                    } catch (IOException e) {
                        // the recording ended; perhaps there is another one
                    }
                }
            });
        }

        /** One that came another way. */
        void add(byte[] points) {
            if (points.length == size(width, height)) {
                to.accept(new Preview(width, height, points));
            }
        }

        /** Options for FFmpeg that make a second output. */
        List<String> output(int seconds) {
            return List.of("-an", "-vf", "select='isnan(prev_selected_t)+gte(t-prev_selected_t\\," + seconds + ")',scale=" + width + ":" + height
                    + ":flags=area,format=yuv420p", "-fps_mode", "passthrough", "-flush_packets", "1", "-f", "rawvideo", "tcp://127.0.0.1:" + server.getLocalPort());
        }

        @Override
        public void close() throws IOException {
            server.close();
        }
    }
}
