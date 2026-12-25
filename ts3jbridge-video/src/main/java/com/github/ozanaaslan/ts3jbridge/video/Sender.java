package com.github.ozanaaslan.ts3jbridge.video;

import com.github.ozanaaslan.ts3jbridge.api.log.Logger;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/** Records and encodes a source. Handlers are called on threads of its own. */
final class Sender implements AutoCloseable {

    private static final int KEY_EVERY = 2; // seconds; a new viewer waits that long at most
    private static final int BEGIN = 6; // seconds; some drivers accept everything and then give no picture
    private static final int PREVIEW_EVERY = 4; // seconds
    private static final int SILENT = 12; // bytes of sound in a page without any
    private static final int SILENCE = 50; // pages of 20 ms

    /** From the screen, or the speakers, to here; measured with a flash and a beep at the same time. */
    private static final int PICTURE_TAKES = 40;
    private static final int SOUND_TAKES = 75;
    private static final long BEGAN = System.nanoTime();

    interface Recorded {
        /** @param at when it was recorded, in milliseconds */
        void add(byte[] data, int at);
    }

    /** The same for picture and sound, also when the quality changes. */
    static int clock() {
        return (int) ((System.nanoTime() - BEGAN) / 1_000_000);
    }

    private final Tools tools;
    private final Source source;
    private final Quality quality;
    private final Quality smaller; // null: there is only one
    private final Hardware hardware;
    private final Consumer<Preview> preview;
    private final Logger log;
    final int width;
    final int height;
    private final List<Process> running = new CopyOnWriteArrayList<>();
    private volatile boolean closed;
    private volatile byte[] soundHead = new byte[0];
    private volatile int heads;
    private volatile long first;
    private volatile long pictures;
    private volatile long bytes;
    private volatile long latest;
    private volatile OutputStream orders; // null: it takes none

    Sender(Tools tools, Source source, Quality quality, Hardware hardware, Consumer<Preview> preview, Logger log) {
        this(tools, source, quality, null, hardware, preview, log);
    }

    /**
     * @param smaller for people with slow connections, made of the same recording; null if nobody needs it
     * @param preview gets a small picture every few seconds, if something changed
     */
    Sender(Tools tools, Source source, Quality quality, Quality smaller, Hardware hardware, Consumer<Preview> preview, Logger log) {
        this.smaller = smaller;
        this.hardware = hardware;
        this.preview = preview;
        this.tools = tools;
        this.source = source;
        this.quality = quality;
        this.log = log;
        int[] size = quality.fit(source.width(), source.height());
        width = size[0];
        height = size[1];
    }

    /** For the log. */
    String summary() {
        double seconds = first == 0 ? 0 : (System.nanoTime() - first) / 1e9;
        return seconds < 1 ? "No pictures" : String.format(java.util.Locale.ROOT, "%.0f s, %.1f pictures/s, %.1f Mbit/s", seconds, pictures / seconds, bytes * 8 / seconds / 1e6);
    }

    /** Nothing has moved for a while, so nothing is sent. */
    boolean isStill() {
        return latest != 0 && System.nanoTime() - latest > 1_500_000_000L;
    }

    /** What a viewer needs before the first sound; empty until there is some. */
    boolean isClosed() {
        return closed;
    }

    boolean soundHeadReady() {
        return heads == 2;
    }

    byte[] soundHead() {
        return soundHead;
    }

    /** Makes the next picture a whole one, if this way to record can do that. Otherwise one comes every few seconds. */
    void whole(boolean small) {
        OutputStream to = orders;
        if (to != null) {
            try {
                to.write(small ? '1' : '0');
                to.flush();
            } catch (IOException e) {
                // it ended
            }
        }
    }

    /**
     * One attempt: a source in one form, and one way to pack it.
     *
     * @param direct whether the picture never leaves the graphics card; then the command is not one of FFmpeg
     */
    private record Attempt(String name, List<String> command, boolean direct) {}

    /** Gets the smaller picture from FFmpeg, which can only write one thing to its output. */
    private final class Second implements AutoCloseable {
        private final ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());

        Second(Recorded to) throws IOException {
            thread("video-smaller", () -> {
                while (!server.isClosed()) {
                    try (Socket s = server.accept(); InputStream in = s.getInputStream()) {
                        pump(in, new Units.Avi(u -> to.add(u, clock() - PICTURE_TAKES))::add);
                    } catch (IOException | IllegalStateException e) {
                        // the recording ended; perhaps there is another one
                    }
                }
            });
        }

        String address() {
            return "tcp://127.0.0.1:" + server.getLocalPort();
        }

        @Override
        public void close() throws IOException {
            server.close();
        }
    }

    /**
     * @param small what is made of the smaller quality, if there is one
     * @param ended gets the reason when it ends by itself, for example because the window was closed
     */
    void video(Recorded unit, Recorded small, Consumer<String> ended) {
        thread("video-record", () -> {
            boolean any = false;
            try (Preview.Reader tiny = new Preview.Reader(source, preview); Second second = smaller == null ? null : new Second(small)) {
                List<Attempt> ways = new ArrayList<>(ways(tiny, second));
                while (!ways.isEmpty()) {
                    Attempt way = ways.remove(0);
                    boolean came = way.direct ? direct(way, unit, small, tiny) : record(way, unit);
                    any |= came;
                    if (closed) {
                        break;
                    }
                    if (came && broke) {
                        log.warn("Recording with {} stopped working, trying the next way", way.name);
                        continue;
                    }
                    if (isX11Window() && came) {
                        ways = new ArrayList<>(List.of(way)); // it has another size now; if it is gone, this ends at once
                    } else if (any) {
                        break;
                    } else {
                        log.warn("Recording did not work with {}{}", way.name, ways.isEmpty() ? "" : ", trying the next way");
                    }
                }
            } catch (IOException e) {
                log.warn("Video: {}", e.getMessage());
            }
            if (!closed) {
                ended.accept(any ? "It was closed" : "This cannot be recorded");
            }
        });
    }

    private volatile boolean broke; // the program ended with a mistake

    /** Ends it if nothing comes. */
    private void expect(Attempt way, Process p, boolean[] came) {
        thread("video-begin", () -> {
            try {
                if (!p.waitFor(BEGIN, java.util.concurrent.TimeUnit.SECONDS) && !came[0]) {
                    log.warn("{} gives no pictures", way.name);
                    Tools.end(p);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    private void came(Attempt way, boolean[] came, byte[] u) {
        if (!came[0]) {
            came[0] = true;
            first = first == 0 ? System.nanoTime() : first;
            log.info("Recording with {}{}", way.name, smaller == null ? "" : ", also " + smaller.height() + "p");
        }
        pictures++;
        bytes += u.length;
        latest = System.nanoTime();
    }

    /** With the helper for the graphics card. @return whether there was any picture */
    private boolean direct(Attempt way, Recorded unit, Recorded small, Preview.Reader tiny) {
        boolean[] came = new boolean[1];
        broke = false;
        try {
            Process p = start(way.command);
            orders = p.getOutputStream();
            expect(way, p, came);
            Units.Pieces cut = new Units.Pieces((kind, age, u) -> {
                int at = clock() - Math.min(1000, Math.max(0, age));
                switch (kind) {
                    case '0' -> {
                        came(way, came, u);
                        unit.add(u, at);
                    }
                    case '1' -> small.add(u, at);
                    case 'P' -> tiny.add(u);
                    default -> { }
                }
            });
            pump(p.getInputStream(), cut::add);
            broke = !p.waitFor(1, java.util.concurrent.TimeUnit.SECONDS) || p.exitValue() != 0;
            Tools.end(p);
        } catch (IOException | IllegalStateException e) {
            log.warn("Video: {}", e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            orders = null;
        }
        return came[0];
    }

    /** With FFmpeg. @return whether there was any picture */
    private boolean record(Attempt way, Recorded unit) {
        boolean[] came = new boolean[1];
        broke = false;
        try {
            Process p = start(way.command);
            watch(p);
            expect(way, p, came);
            Units.Avi cut = new Units.Avi(u -> {
                came(way, came, u);
                unit.add(u, clock() - PICTURE_TAKES);
            });
            pump(p.getInputStream(), cut::add);
            Tools.end(p);
        } catch (IOException | IllegalStateException e) {
            log.warn("Video: {}", e.getMessage());
        }
        return came[0];
    }

    private boolean isX11Window() {
        return Tools.LINUX && source.kind() == Source.Kind.WINDOW && !source.id().startsWith(Cast.ASK);
    }

    /** X11 keeps recording the old part of a window that changes its size: end it then. */
    private void watch(Process recording) throws IOException {
        if (isX11Window()) {
            Process watching = new ProcessBuilder(tools.helper.toString(), "watch", source.id()).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            running.add(watching);
            if (closed) {
                Tools.end(watching);
            }
            watching.onExit().thenRun(recording::destroy);
            recording.onExit().thenRun(watching::destroy);
        }
    }

    /** How the picture is changed before it is packed. */
    private String filter(Quality q, String format) {
        int[] size = q.fit(source.width(), source.height());
        String flags = ":flags=" + (quality.text() || q != quality ? "lanczos" : "bilinear");
        String fit = "scale=" + size[0] + ":" + size[1];
        if (source.width() == size[0] && source.height() == size[1] && !Tools.LINUX && source.kind() == Source.Kind.SCREEN) {
            fit = "null"; // not a single point changes
        } else if (source.kind() == Source.Kind.CAMERA || Tools.LINUX) { // it can have another size than expected
            fit += ":force_original_aspect_ratio=decrease" + flags + ",pad=" + size[0] + ":" + size[1] + ":-1:-1";
        } else {
            fit += flags;
        }
        // Screens stand still most of the time: then nothing is sent, after one more second in which the picture gets sharp.
        // The numbering makes every picture the next one for the encoder, however long nothing moved.
        String moving = "select='0*st(0\\,if(gt(scene\\,0)\\,n\\,ld(0)))+lte(n-ld(0)\\," + q.rate() + ")',settb=1/" + q.rate() + ",setpts=N";
        return (Tools.LINUX || source.kind() == Source.Kind.CAMERA || q != quality ? "fps=" + q.rate() + "," : "") + fit
                + ",format=" + (q.compression() == Compression.LOSSLESS ? "gbrp" : "yuv420p") + "," + moving + ",format=" + format;
    }

    private List<String> output(Quality q, Hardware.Way way, String to) {
        List<String> c = new ArrayList<>(List.of("-an", "-vf", filter(q, way.format()), "-fps_mode", "cfr", "-r", String.valueOf(q.rate())));
        c.addAll(way.options());
        if (q.compression() != Compression.LOSSLESS) {
            c.addAll(List.of("-b:v", q.kilobits() + "k"));
        }
        c.addAll(List.of("-g", String.valueOf(q.rate() * KEY_EVERY), "-bf", "0", "-flush_packets", "1", "-f", "avi", to));
        return c;
    }

    /** Every form of the source with every encoder that works here, the best one first. */
    private List<Attempt> ways(Preview.Reader tiny, Second second) {
        List<Attempt> all = new ArrayList<>();
        if (tools.card != null && source.kind() != Source.Kind.CAMERA && hardware.direct(quality.compression(), quality.encoder())) {
            List<String> c = new ArrayList<>(List.of(tools.card.toString(), source.kind() == Source.Kind.SCREEN ? "screen" : "window", source.id(),
                    quality.compression().name().toLowerCase(java.util.Locale.ROOT), String.valueOf(tiny.width), String.valueOf(tiny.height)));
            for (Quality q : smaller == null ? List.of(quality) : List.of(quality, smaller)) {
                int[] size = q.fit(source.width(), source.height());
                for (int n : new int[] {size[0], size[1], q.kilobits(), q.rate()}) {
                    c.add(String.valueOf(n));
                }
            }
            all.add(new Attempt("the graphics card alone", c, true));
        }
        for (Hardware.Way way : hardware.ways(quality.compression(), quality.encoder())) {
            for (List<String> input : Tools.LINUX ? linux() : windows()) {
                List<String> c = tools.ffmpeg("-nostdin");
                c.addAll(way.before());
                c.addAll(input);
                c.addAll(output(quality, way, "pipe:1"));
                if (second != null) {
                    c.addAll(output(smaller, way, second.address()));
                }
                c.addAll(tiny.output(PREVIEW_EVERY));
                all.add(new Attempt(way.name(), c, false));
            }
        }
        return all;
    }

    private List<List<String>> linux() {
        String rate = String.valueOf(quality.rate());
        if (source.kind() == Source.Kind.CAMERA) {
            return List.of(List.of("-f", "v4l2", "-input_format", "mjpeg", "-video_size", "1280x720", "-i", source.id()), List.of("-f", "v4l2", "-i", source.id()));
        }
        if (source.id().startsWith(Cast.ASK)) {
            return List.of(List.of("-probesize", "32", "-f", "rawvideo", "-pixel_format", "bgr0", "-video_size", source.width() + "x" + source.height(), "-framerate", rate,
                    "-i", "unix:" + source.id().substring(Cast.ASK.length())));
        }
        List<String> c = new ArrayList<>(List.of("-f", "x11grab", "-framerate", rate));
        if (source.kind() == Source.Kind.WINDOW) {
            c.addAll(List.of("-window_id", source.id()));
        } else {
            String[] corner = source.id().split(",");
            c.addAll(List.of("-grab_x", corner[0], "-grab_y", corner[1], "-video_size", source.width() + "x" + source.height()));
        }
        c.addAll(List.of("-i", System.getenv().getOrDefault("DISPLAY", ":0")));
        return List.of(c);
    }

    private List<List<String>> windows() {
        if (source.kind() == Source.Kind.CAMERA) {
            return List.of(List.of("-f", "dshow", "-rtbufsize", "64M", "-video_size", "1280x720", "-i", "video=" + source.id()),
                    List.of("-f", "dshow", "-rtbufsize", "64M", "-i", "video=" + source.id()));
        }
        String what = source.kind() == Source.Kind.SCREEN ? "hmonitor" : "hwnd";
        return List.of(List.of("-f", "lavfi", "-i", "gfxcapture=" + what + "=" + source.id() + ":max_framerate=" + quality.rate()
                + ":resize_mode=scale_aspect,fps=" + quality.rate() + ",hwdownload,format=bgra"));
    }

    /** @param own the process to leave out if everything is recorded: TeamSpeak, or people would hear themselves */
    void sound(long own, Recorded page) {
        boolean one = source.kind() == Source.Kind.WINDOW && source.process() != own && source.process() != 0;
        // It would wait for 85 ms of sound at once. The size goes by the rate, so it is told a lower one first: 11 ms.
        List<String> encode = tools.ffmpeg("-probesize", "32", "-f", "s16le", "-ar", "6000", "-ch_layout", "stereo", "-i", "pipe:0", "-af", "asetrate=48000", "-c:a", "libopus",
                "-b:a", quality.audio() + "k", "-application", "lowdelay", "-frame_duration", "20", "-page_duration", "20000", "-flush_packets", "1", "-f", "ogg", "pipe:1");
        thread("video-sound", () -> {
            try {
                List<Process> chain = ProcessBuilder.startPipeline(List.of(
                        new ProcessBuilder(tools.helper.toString(), "sound", one ? "include" : "exclude", String.valueOf(one ? source.process() : own))
                                .redirectError(ProcessBuilder.Redirect.DISCARD),
                        new ProcessBuilder(encode).redirectError(ProcessBuilder.Redirect.DISCARD)));
                running.addAll(chain);
                if (closed) {
                    chain.forEach(Tools::end);
                }
                int[] count = new int[1];
                int[] silent = new int[1];
                double[] time = {-1000};
                Units.Sound cut = new Units.Sound(p -> {
                    boolean head = count[0] < 2;
                    if (head) {
                        heads = ++count[0];
                        byte[] both = java.util.Arrays.copyOf(soundHead, soundHead.length + p.length);
                        System.arraycopy(p, 0, both, soundHead.length, p.length);
                        soundHead = both;
                    }
                    double now = clock() - SOUND_TAKES; // they come unevenly, but each is as long as the others
                    time[0] += 20;
                    time[0] = Math.abs(now - time[0]) > 80 ? now : time[0] + (now - time[0]) * 0.02;
                    silent[0] = p.length - 27 - (p[26] & 0xff) > SILENT ? 0 : silent[0] + 1;
                    if (silent[0] < SILENCE || head) {
                        page.add(p, head ? -1 : (int) time[0]); // the first two hold no sound
                    }
                });
                pump(chain.get(1).getInputStream(), cut::add);
                chain.forEach(Tools::end);
                if (!closed) {
                    log.warn("The sound of the computer cannot be recorded here");
                }
            } catch (IOException e) {
                log.warn("Sound: {}", e.getMessage());
            }
        });
    }

    private Process start(List<String> command) throws IOException {
        Process p = new ProcessBuilder(command).start();
        running.add(p);
        if (closed) {
            Tools.end(p);
        }
        thread("video-errors", () -> {
            try (java.io.BufferedReader r = p.errorReader()) {
                String line;
                for (int n = 0; (line = r.readLine()) != null;) {
                    if (n++ < 5 && !closed) {
                        log.debug("Recording: {}", line);
                    }
                }
            } catch (IOException e) {
                // it ended
            }
        });
        return p;
    }

    interface Bytes {
        void add(byte[] data, int length);
    }

    static void pump(InputStream in, Bytes to) {
        byte[] buffer = new byte[1 << 16];
        try {
            int n;
            while ((n = in.read(buffer)) > 0) {
                to.add(buffer, n);
            }
        } catch (IOException e) {
            // the program was ended
        }
    }

    static Thread thread(String name, Runnable what) {
        Thread t = new Thread(what, name);
        t.setDaemon(true);
        t.start();
        return t;
    }

    @Override
    public void close() {
        closed = true;
        running.forEach(Tools::end);
    }
}
