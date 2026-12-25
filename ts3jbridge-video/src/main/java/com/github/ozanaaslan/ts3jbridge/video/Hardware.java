package com.github.ozanaaslan.ts3jbridge.video;

import com.github.ozanaaslan.ts3jbridge.api.log.Logger;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Finds out what this computer can pack and unpack, by trying it: drivers promise things that fail, hang or keep
 * pictures back. Takes some seconds, so the result is kept for a while.
 */
final class Hardware {

    private static final int WIDTH = 1280;
    private static final int HEIGHT = 720;
    private static final int PICTURES = 60;
    private static final int ROUNDS = 6;
    private static final int LATE = 2; // so many pictures may be kept back

    /**
     * A way to pack pictures.
     *
     * @param before for FFmpeg, in front of the input
     * @param format the points it wants, and how they get to the graphics card
     */
    record Way(String name, Compression compression, boolean card, List<String> before, String format, List<String> options) {}

    /** @param cost time of the processor for one picture, in milliseconds */
    record Found(Way way, double cost) {}

    private final Map<Compression, List<Found>> ways = new EnumMap<>(Compression.class);
    private final Map<Compression, List<String>> unpacking = new EnumMap<>(Compression.class);
    private final java.util.Set<Compression> direct = java.util.EnumSet.noneOf(Compression.class);

    private Hardware() {}

    /** The best one first; empty if this computer cannot make it. */
    List<Way> ways(Compression c, Quality.Encoder by) {
        List<Way> all = ways.getOrDefault(c, List.of()).stream().map(Found::way).toList();
        List<Way> wanted = all.stream().filter(w -> by == Quality.Encoder.AUTO || w.card == (by == Quality.Encoder.CARD)).toList();
        return wanted.isEmpty() ? all : wanted;
    }

    /** Whether a screen can be recorded and packed without ever leaving the graphics card. */
    boolean direct(Compression c, Quality.Encoder by) {
        return by != Quality.Encoder.PROCESSOR && direct.contains(c);
    }

    boolean can(Compression c) {
        return ways.containsKey(c);
    }

    /** Options for FFmpeg in front of the input: the graphics card only if that is less work for the processor. */
    List<String> unpacking(Compression c) {
        return unpacking.getOrDefault(c, List.of());
    }

    /** One line for the user. */
    String summary() {
        List<String> card = new ArrayList<>();
        List<String> processor = new ArrayList<>();
        ways.forEach((c, all) -> (all.get(0).way.card ? card : processor).add(c.label));
        return (card.isEmpty() ? "" : "Graphics card: " + String.join(", ", card) + ". ") + (processor.isEmpty() ? "" : "Processor: " + String.join(", ", processor) + ". ")
                + "Watching: " + (unpacking.isEmpty() ? "processor." : "graphics card.");
    }

    // ---- kept

    private static final String VERSION = "3";

    String save(long now) {
        StringBuilder s = new StringBuilder(VERSION + " " + now);
        ways.values().forEach(all -> all.forEach(f -> s.append(" w:").append(all().indexOf(f.way)).append(':').append(f.cost)));
        unpacking.forEach((c, o) -> s.append(" u:").append(c.name()).append(':').append(o.get(1)));
        direct.forEach(c -> s.append(" d:").append(c.name()));
        return s.toString();
    }

    /** What was found less than a week ago; null if there is nothing useful. */
    static Hardware read(String saved, long now) {
        try {
            String[] p = saved.split(" ");
            if (!p[0].equals(VERSION) || Math.abs(now - Long.parseLong(p[1])) > TimeUnit.DAYS.toMillis(7)) {
                return null;
            }
            Hardware h = new Hardware();
            List<Way> all = all();
            for (int i = 2; i < p.length; i++) {
                String[] v = p[i].split(":");
                if (v[0].equals("w")) {
                    Way w = all.get(Integer.parseInt(v[1]));
                    h.ways.computeIfAbsent(w.compression, c -> new ArrayList<>()).add(new Found(w, Double.parseDouble(v[2])));
                } else if (v[0].equals("d")) {
                    h.direct.add(Compression.valueOf(v[1]));
                } else {
                    h.unpacking.put(Compression.valueOf(v[1]), List.of("-hwaccel", v[2]));
                }
            }
            return h.can(Compression.H264) ? h : null;
        } catch (RuntimeException e) {
            return null; // another computer, or an earlier version
        }
    }

    // ---- trying

    static Hardware look(Tools tools, Logger log) {
        long start = System.nanoTime();
        Hardware h = new Hardware();
        for (Way w : all()) {
            List<Found> known = h.ways.getOrDefault(w.compression, List.of());
                String program = w.name;
                if (known.stream().anyMatch(f -> f.way.name.equals(program))) {
                    continue; // works already with better settings
                }
                List<byte[]> made = new ArrayList<>();
                double cost = pack(tools, w, made);
                if (cost >= 0) {
                    h.ways.computeIfAbsent(w.compression, c -> new ArrayList<>()).add(new Found(w, cost));
                    if (known.isEmpty()) {
                        h.compare(tools, w.compression, made, log);
                    }
                }
            log.debug("{} for {}: {}", w.name, w.compression, cost < 0 ? "does not work here" : Math.round(cost * 10) / 10.0 + " ms of the processor for a picture");
        }
        for (Compression c : List.of(Compression.H264, Compression.H265, Compression.AV1)) {
            if (tools.card != null && h.can(c)) {
                boolean works = packDirectly(tools, c);
                log.debug("{} without leaving the graphics card: {}", c, works ? "works" : "does not work here");
                if (works) {
                    h.direct.add(c);
                }
            }
        }
        // The graphics card leaves the processor to games, so it only comes second if it is clearly more work.
        h.ways.values().forEach(l -> l.sort(java.util.Comparator.comparingDouble(f -> f.way.card ? f.cost * 0.7 : f.cost)));
        log.info("Video on this computer: {} Checked in {} ms", h.summary(), (System.nanoTime() - start) / 1_000_000);
        return h;
    }

    /** @return milliseconds of the processor for a picture, -1 if it does not work */
    private static double pack(Tools tools, Way w, List<byte[]> made) {
        List<String> c = tools.ffmpeg();
        c.addAll(w.before);
        c.addAll(List.of("-probesize", "32", "-f", "rawvideo", "-pixel_format", "yuv420p", "-video_size", WIDTH + "x" + HEIGHT, "-framerate", "30", "-i", "pipe:0",
                "-vf", "format=" + w.format));
        c.addAll(w.options);
        c.addAll(List.of("-b:v", "4000k", "-g", "60", "-bf", "0", "-flush_packets", "1", "-f", "avi", "pipe:1"));
        Process p = null;
        try {
            p = new ProcessBuilder(c).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            Process running = p;
            AtomicInteger came = new AtomicInteger();
            double[] begin = new double[1];
            List<byte[]> units = Collections.synchronizedList(made);
            Sender.thread("video-check", () -> Sender.pump(running.getInputStream(), new Units.Avi(u -> {
                units.add(u);
                if (came.incrementAndGet() == 1) {
                    begin[0] = spent(running); // starting does not count
                }
            })::add));
            try (OutputStream in = p.getOutputStream()) {
                for (int i = 0; i < PICTURES; i++) {
                    in.write(picture(i));
                    in.flush();
                }
                long until = System.nanoTime() + 2_500_000_000L;
                while (came.get() < PICTURES - LATE && p.isAlive() && System.nanoTime() < until) {
                    Thread.sleep(10); // it must give them without knowing that the video ends
                }
                double spent = spent(p) - begin[0];
                if (came.get() < PICTURES - LATE || !w.compression.isKey(made.get(0))) {
                    return -1;
                }
                return Math.max(0, spent / PICTURES);
            }
        } catch (IOException e) {
            return -1; // it ended by itself
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return -1;
        } finally {
            Tools.end(p);
        }
    }

    private static boolean packDirectly(Tools tools, Compression c) {
        Process p = null;
        try {
            p = new ProcessBuilder(tools.card.toString(), "test", "0", c.name().toLowerCase(java.util.Locale.ROOT), "0", "0", String.valueOf(WIDTH), String.valueOf(HEIGHT), "4000", "30")
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            Process running = p;
            java.util.concurrent.CountDownLatch enough = new java.util.concurrent.CountDownLatch(PICTURES - LATE);
            java.util.concurrent.atomic.AtomicReference<byte[]> first = new java.util.concurrent.atomic.AtomicReference<>();
            Sender.thread("video-check", () -> Sender.pump(running.getInputStream(), new Units.Pieces((kind, age, unit) -> {
                first.compareAndSet(null, unit);
                enough.countDown();
            })::add));
            return enough.await(3, TimeUnit.SECONDS) && c.isKey(first.get());
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            Tools.end(p);
        }
    }

    private static double spent(Process p) {
        return p.info().totalCpuDuration().map(Duration::toNanos).orElse(0L) / 1e6;
    }

    /** Something that moves, over a quiet background. */
    private static byte[] picture(int number) {
        byte[] p = new byte[WIDTH * HEIGHT * 3 / 2];
        for (int y = 0; y < HEIGHT; y++) {
            for (int x = 0; x < WIDTH; x++) {
                boolean moving = x > 200 && x < 700 && y > 100 && y < 400;
                p[y * WIDTH + x] = (byte) (moving ? (x + 7 * number) * (y >> 4) : (x >> 3) + (y >> 3));
            }
        }
        java.util.Arrays.fill(p, WIDTH * HEIGHT, p.length, (byte) 128);
        return p;
    }

    /** Pictures have to come back from the graphics card to be shown here, so it is not always less work. */
    private void compare(Tools tools, Compression c, List<byte[]> made, Logger log) {
        if (c == Compression.LOSSLESS) {
            return; // no graphics card can
        }
        double processor = unpack(tools, c, made, List.of("-threads", "1"));
        double best = processor < 0 ? Double.MAX_VALUE : processor * 0.8; // it has to be worth it
        for (String by : Tools.LINUX ? List.of("vaapi", "cuda") : List.of("d3d11va", "dxva2", "cuda")) {
            if (by.equals("cuda") && Tools.LINUX && !Files.exists(Path.of("/proc/driver/nvidia"))) {
                continue;
            }
            List<String> options = List.of("-hwaccel", by);
            double cost = unpack(tools, c, made, options);
            log.debug("Unpacking {} with {}: {}, with the processor {}", c, by, cost < 0 ? "does not work here" : Math.round(cost * 10) / 10.0 + " ms", Math.round(processor * 10) / 10.0);
            if (cost >= 0 && cost < best) {
                best = cost;
                unpacking.put(c, options);
            }
        }
    }

    private static double unpack(Tools tools, Compression c, List<byte[]> made, List<String> options) {
        List<String> all = tools.ffmpeg("-loglevel", "warning");
        all.addAll(options);
        all.addAll(List.of("-f", c.format(), "-i", "pipe:0", "-vf", "format=bgr0", "-f", "null", "-"));
        Process p = null;
        try {
            p = new ProcessBuilder(all).redirectErrorStream(true).start();
            Process running = p;
            StringBuilder said = new StringBuilder();
            Thread reader = Sender.thread("video-check", () -> Sender.pump(running.getInputStream(), (d, n) -> said.append(new String(d, 0, n, java.nio.charset.StandardCharsets.ISO_8859_1))));
            double before;
            try (OutputStream in = p.getOutputStream()) {
                in.write(c.head(WIDTH, HEIGHT));
                int number = 0;
                for (int round = 0; round < ROUNDS; round++) {
                    for (byte[] u : List.copyOf(made)) {
                        in.write(c.before(u, number++));
                        in.write(u);
                    }
                }
                in.write(c.after());
                in.flush();
                before = made.size() * (double) ROUNDS;
            }
            // the time is only known while it runs
            double spent = 0;
            long until = System.nanoTime() + 4_000_000_000L;
            while (p.isAlive() && System.nanoTime() < until) {
                spent = p.info().totalCpuDuration().map(Duration::toNanos).orElse((long) (spent * 1e6)) / 1e6;
                Thread.sleep(5);
            }
            reader.join(500);
            boolean fine = p.waitFor(0, TimeUnit.SECONDS) && p.exitValue() == 0 && !said.toString().toLowerCase(java.util.Locale.ROOT).contains("fail");
            return fine ? spent / before : -1;
        } catch (IOException e) {
            return -1;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return -1;
        } finally {
            Tools.end(p);
        }
    }

    // ---- what there is

    private static Way card(String name, Compression c, String... options) {
        List<String> all = new ArrayList<>(List.of("-c:v", name));
        all.addAll(List.of(options));
        return new Way(name, c, true, List.of(), "nv12", all);
    }

    private static List<Way> all() {
        List<Way> all = new ArrayList<>();
        Map<Compression, String> names = new java.util.LinkedHashMap<>();
        names.put(Compression.H264, "h264");
        names.put(Compression.H265, "hevc");
        names.put(Compression.AV1, "av1");
        names.forEach((c, n) -> {
            if (!Tools.LINUX || Files.exists(Path.of("/proc/driver/nvidia"))) {
                all.add(card(n + "_nvenc", c, "-preset", "p4", "-tune", "ll", "-rc", "vbr", "-zerolatency", "1"));
            }
            if (Tools.LINUX) { // AMD and Intel
                for (String device : List.of("/dev/dri/renderD128", "/dev/dri/renderD129")) {
                    if (Files.exists(Path.of(device))) {
                        all.add(new Way(n + "_vaapi", c, true, List.of("-vaapi_device", device), "nv12,hwupload", List.of("-c:v", n + "_vaapi")));
                    }
                }
            } else { // whatever driver there is: not every setting gives pictures everywhere
                // The others always send as much as they may, even if hardly anything moves, or leave out pictures.
                all.add(card(n + "_mf", c, "-hw_encoding", "1", "-flags", "low_delay", "-rate_control", "u_vbr"));
                all.add(card(n + "_mf", c, "-hw_encoding", "1", "-flags", "low_delay", "-rate_control", "ld_vbr"));
                all.add(card(n + "_mf", c, "-hw_encoding", "1", "-flags", "low_delay", "-rate_control", "ld_vbr", "-scenario", "display_remoting"));
                all.add(card(n + "_mf", c, "-hw_encoding", "1", "-rate_control", "ld_vbr"));
            }
        });
        all.add(new Way("libopenh264", Compression.H264, false, List.of(), "yuv420p", List.of("-c:v", "libopenh264")));
        int threads = Math.max(2, Math.min(8, Runtime.getRuntime().availableProcessors() / 2));
        all.add(new Way("libvpx-vp9", Compression.LOSSLESS, false, List.of(), "gbrp", List.of("-c:v", "libvpx-vp9", "-lossless", "1", "-deadline", "realtime",
                "-cpu-used", "8", "-row-mt", "1", "-tile-columns", "2", "-threads", Integer.toString(threads), "-lag-in-frames", "0")));
        return all;
    }
}
