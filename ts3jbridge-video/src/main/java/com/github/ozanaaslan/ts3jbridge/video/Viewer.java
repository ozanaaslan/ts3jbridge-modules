package com.github.ozanaaslan.ts3jbridge.video;

import com.github.ozanaaslan.ts3jbridge.api.log.Logger;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.LineUnavailableException;
import javax.sound.sampled.SourceDataLine;

/** Decodes what somebody sends: pictures to a handler, sound to the speakers. What arrives never gets into this process undecoded. */
final class Viewer implements AutoCloseable {

    private static final int MOST_WAITING = 90; // units
    private static final int LATE = 48000 * 4 * 3 / 10; // bytes of sound, 300 ms
    private static final int SPEAKERS = 40; // milliseconds of sound that have to wait there, so that it has no gaps

    private final Tools tools;
    private final Logger log;
    private final int width;
    private final int height;
    private final Compression compression;
    private final List<String> unpacking;
    private final BiConsumer<byte[], Integer> picture;
    private final Feed video = new Feed();
    private final Feed sound = new Feed();
    private final AtomicInteger soundWaiting = new AtomicInteger();
    private volatile boolean closed;
    private volatile boolean needKey = true;
    private volatile double volume = 1;
    private boolean soundStarted;
    private volatile long first;
    private volatile long pictures;
    private volatile int late;
    private final Sync sync = new Sync();
    private final ConcurrentLinkedQueue<double[]> decoding = new ConcurrentLinkedQueue<>(); // recorded, begun
    private final ConcurrentLinkedQueue<Integer> pages = new ConcurrentLinkedQueue<>(); // when each was recorded
    private volatile double takes = 45; // milliseconds to decode a picture
    private volatile double apart;
    private volatile double shown; // when something is seen, minus when it was recorded

    private record Piece(byte[] data, int recorded) {}

    private record Heard(byte[] sound, int recorded) {}

    /** One decoder and what waits for it. */
    private static final class Feed {
        final LinkedBlockingQueue<Piece> queue = new LinkedBlockingQueue<>();
        volatile Process process;
    }

    /**
     * @param unpacking options that let the graphics card do it, or none
     * @param picture   gets the points of each picture (blue, green, red, unused), only valid during the call
     */
    Viewer(Tools tools, int width, int height, Compression compression, List<String> unpacking, BiConsumer<byte[], Integer> picture, Logger log) {
        this.compression = compression;
        this.unpacking = unpacking;
        this.tools = tools;
        this.width = width;
        this.height = height;
        this.picture = picture;
        this.log = log;
    }

    /** For the log. */
    String summary() {
        double seconds = first == 0 ? 0 : (System.nanoTime() - first) / 1e9;
        return seconds < 1 ? "No pictures" : String.format(java.util.Locale.ROOT, "%.0f s, %.1f pictures/s, fell behind %d time(s)", seconds, pictures / seconds, late);
    }

    void start() throws IOException {
        ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress()); // a pipe is too slow for raw pictures
        server.setReceiveBufferSize(4 << 20);
        server.setSoTimeout(15_000);
        List<String> command = tools.ffmpeg(unpacking.toArray(String[]::new));
        // Several threads would keep pictures back, except for the parts of a VP9 picture.
        command.addAll(compression == Compression.LOSSLESS ? List.of("-threads", "4", "-thread_type", "slice") : List.of("-threads", "1"));
        command.addAll(List.of("-probesize", "32", "-fpsprobesize", "0", "-analyzeduration", "0", "-flags", "low_delay", "-f", compression.format(),
                "-protocol_whitelist", "pipe", "-i", "pipe:0", "-an", "-vf", "scale=" + width + ":" + height + ":flags=bilinear", "-fps_mode", "passthrough",
                "-f", "rawvideo", "-pix_fmt", "bgr0", "tcp://127.0.0.1:" + server.getLocalPort()));
        Process p = new ProcessBuilder(command)
                .redirectError(ProcessBuilder.Redirect.DISCARD).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        video.process = p;
        feed("video-feed", video, true);
        Sender.thread("video-pictures", () -> {
            try (server; Socket s = server.accept(); InputStream in = s.getInputStream()) {
                byte[] points = new byte[width * height * 4];
                while (in.readNBytes(points, 0, points.length) == points.length && !closed) {
                    if (pictures++ == 0) {
                        first = System.nanoTime();
                    }
                    double[] of = decoding.poll();
                    if (of != null) {
                        double now = Sync.now();
                        takes += (Math.min(300, now - of[1]) - takes) * 0.05;
                        if (of[0] >= 0) {
                            shown = now - of[0];
                        }
                    }
                    picture.accept(points, width);
                }
            } catch (IOException e) {
                if (!closed) {
                    log.debug("Pictures ended: {}", e.getMessage());
                }
            }
        });
    }

    void video(byte[] unit, int recorded) {
        if (needKey && !compression.isKey(unit)) {
            return;
        }
        needKey = false;
        if (video.queue.size() > MOST_WAITING) { // this computer cannot keep up
            log.debug("Too slow to show every picture");
            late++;
            video.queue.clear();
            needKey = true;
            return;
        }
        if (recorded >= 0) {
            double now = Sync.now();
            sync.picture(recorded, now, now + takes);
        }
        video.queue.add(new Piece(unit, recorded));
    }

    void sound(byte[] pages, int recorded) {
        if (!soundStarted) {
            soundStarted = true;
            try {
                sound.process = new ProcessBuilder(tools.ffmpeg("-probesize", "32", "-analyzeduration", "0", "-f", "ogg", "-protocol_whitelist", "pipe", "-i",
                        "pipe:0", "-vn", "-f", "s16le", "-ar", "48000", "-ch_layout", "stereo", "-flush_packets", "1", "pipe:1"))
                        .redirectError(ProcessBuilder.Redirect.DISCARD).start();
                feed("video-sound-feed", sound, false);
                Process p = sound.process;
                Sender.thread("video-speaker", () -> play(p.getInputStream()));
            } catch (IOException e) {
                log.warn("Sound: {}", e.getMessage());
            }
        }
        if (sound.queue.size() < 500) {
            sound.queue.add(new Piece(pages, recorded));
        }
    }

    private void feed(String name, Feed feed, boolean pictures) {
        Sender.thread(name, () -> {
            try (OutputStream out = feed.process.getOutputStream()) {
                if (pictures) {
                    out.write(compression.head(width, height));
                }
                long number = 0;
                while (!closed) {
                    Piece piece = feed.queue.take();
                    byte[] next = piece.data;
                    if (pictures) {
                        double wait = piece.recorded < 0 ? 0 : sync.due(piece.recorded) - takes - Sync.now();
                        if (wait > 1) {
                            Thread.sleep((long) Math.min(wait, 1000));
                        }
                        decoding.add(new double[] {piece.recorded, Sync.now()});
                        out.write(compression.before(next, number++));
                    }
                    if (!pictures && piece.recorded >= 0) {
                        this.pages.add(piece.recorded);
                    }
                    out.write(next);
                    if (pictures) {
                        out.write(compression.after());
                    }
                    out.flush();
                }
            } catch (IOException | InterruptedException e) {
                // the decoder ended
            }
        });
    }

    private void play(InputStream in) {
        LinkedBlockingQueue<Heard> ready = new LinkedBlockingQueue<>();
        Sender.thread("video-sound-read", () -> {
            byte[] part = new byte[48000 * 4 / 50];
            try {
                while (in.readNBytes(part, 0, part.length) == part.length && !closed) {
                    Integer recorded = pages.poll();
                    if (recorded == null && soundWaiting.get() > LATE) { // the clocks of two computers differ: rather a small gap than growing delay
                        while (soundWaiting.get() > LATE / 3) {
                            Heard old = ready.poll();
                            if (old == null) {
                                break;
                            }
                            soundWaiting.addAndGet(-old.sound.length);
                        }
                    }
                    soundWaiting.addAndGet(part.length);
                    if (recorded != null) {
                        double now = Sync.now();
                        sync.sound(recorded, now, now + SPEAKERS);
                    }
                    ready.add(new Heard(part.clone(), recorded == null ? -1 : recorded));
                }
            } catch (IOException e) {
                // the decoder ended
            }
        });
        AudioFormat format = new AudioFormat(48000, 16, 2, true, false);
        try (SourceDataLine line = AudioSystem.getSourceDataLine(format)) {
            line.open(format, 48000 * 4 / 10);
            line.start();
            while (!closed) {
                Heard heard = ready.poll(1, java.util.concurrent.TimeUnit.SECONDS);
                if (heard != null) {
                    byte[] part = heard.sound;
                    soundWaiting.addAndGet(-part.length);
                    if (heard.recorded >= 0) {
                        double now = Sync.now();
                        double queued = (line.getBufferSize() - line.available()) / 192.0; // is heard before
                        double early = sync.due(heard.recorded) - now - queued;
                        if (early < -60) {
                            continue; // too late: rather a small gap than sound behind the picture
                        }
                        if (early > 25) {
                            Thread.sleep((long) Math.min(early - 5, 1000));
                        }
                        apart = shown == 0 ? 0 : Sync.now() + (line.getBufferSize() - line.available()) / 192.0 - heard.recorded - shown;
                    }
                    loudness(part, volume);
                    line.write(part, 0, part.length);
                }
            }
        } catch (LineUnavailableException | IllegalArgumentException | InterruptedException e) {
            log.warn("No speakers for the sound of the video: {}", e.getMessage());
        }
    }

    static void loudness(byte[] part, double volume) {
        if (volume != 1) {
            for (int i = 0; i + 1 < part.length; i += 2) {
                int v = (int) (((part[i] & 0xff) | part[i + 1] << 8) * volume);
                part[i] = (byte) v;
                part[i + 1] = (byte) (v >> 8);
            }
        }
    }

    /** How many milliseconds the sound is behind the picture. */
    double apart() {
        return apart;
    }

    /** From 0 to 1. */
    void setVolume(double value) {
        volume = value;
    }

    @Override
    public void close() {
        closed = true;
        for (Feed f : List.of(video, sound)) {
            f.queue.add(new Piece(new byte[0], -1));
            Tools.end(f.process);
        }
    }
}
