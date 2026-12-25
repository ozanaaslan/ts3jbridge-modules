package com.github.ozanaaslan.ts3jbridge.video;

import com.github.ozanaaslan.ts3jbridge.api.util.Places;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The programs that do the work: FFmpeg and the small helper. They run apart from TeamSpeak. */
final class Tools {

    static final boolean LINUX = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("linux");
    /**
     * The desktop has to be asked for its screens: on Wayland programs only see the windows of X11 programs. The Flatpak
     * of TeamSpeak hides from it that this is Wayland, so there the desktop is always asked.
     */
    static final boolean WAYLAND = LINUX && (System.getenv("WAYLAND_DISPLAY") != null || "wayland".equals(System.getenv("XDG_SESSION_TYPE")) || Places.isFlatpak());

    private static final String[] FFMPEG = LINUX ? new String[] {"ffmpeg", "libavcodec.so.62", "libavdevice.so.62", "libavfilter.so.11", "libavformat.so.62",
        "libavutil.so.60", "libswresample.so.6", "libswscale.so.9", "libva.so.2", "libva-drm.so.2", "libdrm.so.2"} : new String[] {"ffmpeg.exe", "avcodec-62.dll", "avdevice-62.dll", "avfilter-11.dll", "avformat-62.dll", "avutil-60.dll",
        "swresample-6.dll", "swscale-9.dll"};
    private static final Pattern CAMERA = Pattern.compile("\"([^\"]+)\" \\((?:video|video, audio|audio, video)\\)");

    private static final String HELPER = LINUX ? "screenhelper" : "screenhelper.exe";

    final Path ffmpeg;
    final Path helper;
    /** Records and packs on the graphics card, only for Windows; null if this build lacks it. */
    final Path card;
    /** Only for Wayland; null if this build lacks it. */
    final Path cast;

    private Tools(Path folder) {
        ffmpeg = folder.resolve(LINUX ? "ffmpeg" : "ffmpeg.exe");
        helper = folder.resolve(HELPER);
        card = !LINUX && Files.exists(folder.resolve("screencast.exe")) ? folder.resolve("screencast.exe") : null;
        cast = WAYLAND && Files.exists(folder.resolve("castscreen")) ? folder.resolve("castscreen") : null;
    }

    static boolean supported() {
        return LINUX || System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
    }

    /** Puts them into the folder, if they are not there yet. */
    static Tools unpack(Path folder) throws IOException {
        Files.createDirectories(folder);
        for (String name : FFMPEG) {
            put("/org/bytedeco/ffmpeg/" + (LINUX ? "linux" : "windows") + "-x86_64/" + name, folder.resolve(name));
        }
        put("/bin/" + HELPER, folder.resolve(HELPER));
        if (!LINUX && Tools.class.getResource("/bin/screencast.exe") != null) {
            put("/bin/screencast.exe", folder.resolve("screencast.exe"));
        }
        if (WAYLAND && Tools.class.getResource("/bin/castscreen") != null) {
            put("/bin/castscreen", folder.resolve("castscreen"));
        }
        Tools tools = new Tools(folder);
        if (LINUX && !(tools.ffmpeg.toFile().setExecutable(true) && tools.helper.toFile().setExecutable(true)
                && (tools.cast == null || tools.cast.toFile().setExecutable(true)))) {
            throw new IOException("Programs may not be started in " + folder);
        }
        return tools;
    }

    private static void put(String from, Path to) throws IOException {
        try (InputStream in = Tools.class.getResourceAsStream(from)) {
            if (in == null) {
                throw new IOException("This build of the module lacks " + from);
            }
            byte[] fresh = in.readAllBytes();
            // virus scanners look at new files for seconds, so only write what changed
            if (!Files.exists(to) || Files.size(to) != fresh.length || !Arrays.equals(fresh, Files.readAllBytes(to))) {
                Files.write(to, fresh);
            }
        }
    }

    List<String> ffmpeg(String... args) {
        List<String> all = new ArrayList<>();
        if (LINUX) { // its libraries only find each other this way; env turns into FFmpeg, so it stays one process
            String before = System.getenv("LD_LIBRARY_PATH");
            all.addAll(List.of("env", "LD_LIBRARY_PATH=" + ffmpeg.getParent() + (before == null || before.isEmpty() ? "" : ":" + before)));
            if (System.getenv("LIBVA_DRIVERS_PATH") == null) { // every distribution has another place for the graphics drivers
                all.add("LIBVA_DRIVERS_PATH=/usr/lib/x86_64-linux-gnu/dri:/usr/lib64/dri:/usr/lib64/dri-nonfree:/usr/lib/dri"
                        + ":/usr/lib/x86_64-linux-gnu/GL/lib/dri:/usr/lib/x86_64-linux-gnu/dri/intel-vaapi-driver");
            }
        }
        all.addAll(List.of(ffmpeg.toString(), "-hide_banner", "-loglevel", "error"));
        all.addAll(List.of(args));
        return all;
    }

    // ---- what can be shared

    List<Source> screensAndWindows() throws IOException {
        Process p = new ProcessBuilder(helper.toString(), "list").redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(p.getInputStream()))) {
            List<Source> all = new ArrayList<>();
            if (cast != null) {
                all.add(new Source(Source.Kind.SCREEN, Cast.ASK, 0, 1920, 1080, "Choose a screen or window", null));
            }
            while (true) {
                ByteArrayOutputStream line = new ByteArrayOutputStream();
                int c;
                while ((c = in.read()) >= 0 && c != '\n') {
                    line.write(c);
                }
                if (c < 0) {
                    return all;
                }
                byte[] picture = new byte[Source.WIDTH * Source.HEIGHT * 4];
                in.readFully(picture);
                String[] f = line.toString(StandardCharsets.UTF_8).split("\t", 6);
                all.add(new Source(f[0].equals("screen") ? Source.Kind.SCREEN : Source.Kind.WINDOW, f[1], Long.parseLong(f[2]),
                        Integer.parseInt(f[3]), Integer.parseInt(f[4]), f[5], Source.picture(picture)));
            }
        } finally {
            p.destroyForcibly();
        }
    }

    /** Does not switch the cameras on. */
    List<Source> cameras() throws IOException {
        if (LINUX) {
            return camerasOf(Path.of("/sys/class/video4linux")).stream().filter(c -> Files.exists(Path.of(c.id()))).toList(); // a Flatpak sees their names, not them
        }
        List<String> c = new ArrayList<>(List.of(ffmpeg.toString(), "-hide_banner", "-nostdin", "-list_devices", "true", "-f", "dshow", "-i", "dummy"));
        Process p = new ProcessBuilder(c).redirectErrorStream(true).start();
        String text = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        List<Source> all = new ArrayList<>();
        Matcher m = CAMERA.matcher(text);
        while (m.find()) {
            all.add(new Source(Source.Kind.CAMERA, m.group(1), 0, 1280, 720, m.group(1), null));
        }
        return all;
    }

    /** On Linux: a camera has several entries, the first one has the pictures. */
    static List<Source> camerasOf(Path folder) throws IOException {
        List<Source> all = new ArrayList<>();
        if (!Files.isDirectory(folder)) {
            return all;
        }
        try (var entries = Files.list(folder)) {
            for (Path p : entries.sorted().toList()) {
                String id = p.getFileName().toString();
                if (id.startsWith("video") && Files.exists(p.resolve("index")) && Files.readString(p.resolve("index")).strip().equals("0")) {
                    String name = Files.exists(p.resolve("name")) ? Files.readString(p.resolve("name")).strip() : id;
                    all.add(new Source(Source.Kind.CAMERA, "/dev/" + id, 0, 1280, 720, name, null));
                }
            }
        }
        return all;
    }

    static void end(Process p) {
        if (p != null) {
            p.descendants().forEach(ProcessHandle::destroyForcibly);
            p.destroyForcibly();
            try {
                p.waitFor(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
