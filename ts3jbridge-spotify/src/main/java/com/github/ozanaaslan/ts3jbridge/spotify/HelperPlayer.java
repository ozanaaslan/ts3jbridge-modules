package com.github.ozanaaslan.ts3jbridge.spotify;

import com.github.ozanaaslan.ts3jbridge.api.log.Logger;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Uses a small helper: the script spotify.ps1 on Windows, the program spotifyhelper on Linux. It is a program of its
 * own on purpose: whatever happens while it operates Spotify, TeamSpeak is not affected. It ends by itself when
 * TeamSpeak does.
 */
final class HelperPlayer implements Player {

    static final boolean WINDOWS = System.getProperty("os.name").startsWith("Windows");
    static final boolean LINUX = System.getProperty("os.name").startsWith("Linux");

    private final Process process;
    private final OutputStream commands;
    private final Listener listener;
    private final Logger logger;
    private volatile boolean closed;

    HelperPlayer(Path folder, Listener listener, Logger logger) throws IOException {
        this.listener = listener;
        this.logger = logger;
        Files.createDirectories(folder);
        process = new ProcessBuilder(WINDOWS ? windows(folder) : linux(folder)).redirectError(folder.resolve("spotify-errors.txt").toFile()).start();
        commands = process.getOutputStream();
        Thread reader = new Thread(this::read, "spotify-reader");
        reader.setDaemon(true);
        reader.setContextClassLoader(HelperPlayer.class.getClassLoader());
        reader.start();
    }

    private static List<String> windows(Path folder) throws IOException {
        Path script = unpack("/spotify.ps1", folder.resolve("spotify.ps1"));
        String windows = System.getenv().getOrDefault("SystemRoot", "C:\\Windows");
        return List.of(windows + "\\System32\\WindowsPowerShell\\v1.0\\powershell.exe", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass",
                "-File", script.toString());
    }

    private static List<String> linux(Path folder) throws IOException {
        Path program = unpack("/bin/spotifyhelper", folder.resolve("spotifyhelper"));
        if (!program.toFile().setExecutable(true)) {
            throw new IOException("Programs may not be started in " + folder);
        }
        return List.of(program.toString());
    }

    private static Path unpack(String from, Path to) throws IOException {
        try (InputStream in = HelperPlayer.class.getResourceAsStream(from)) {
            if (in == null) {
                throw new IOException("This build of the module lacks " + from);
            }
            Files.deleteIfExists(to); // not overwritten: an old helper may still be ending
            Files.copy(in, to);
        }
        return to;
    }

    private void read() {
        try (BufferedReader in = process.inputReader(StandardCharsets.UTF_8)) {
            for (String line; (line = in.readLine()) != null && !closed; ) {
                try {
                    handle(line.split("\t", -1));
                } catch (RuntimeException e) {
                    logger.warn("Reading from Spotify failed: {}", e.toString());
                }
            }
        } catch (IOException e) {
            logger.debug("Reading from Spotify ended: {}", e.toString());
        }
        if (!closed) {
            logger.warn("The helper for Spotify ended, see spotify-errors.txt in the module's folder");
            listener.playback(null);
        }
    }

    private void handle(String[] w) {
        switch (w[0]) {
            case "none" -> listener.playback(null);
            case "started" -> listener.started(null);
            case "failed" -> listener.started(w.length > 1 ? w[1] : "unknown");
            case "state" -> {
                Song song = new Song(w[5], Integer.parseInt(w[4]), Message.clean(w[6]), Message.clean(w[7]), Message.clean(w[8]), Long.parseLong(w[3]),
                        w.length > 9 ? w[9] : "");
                listener.playback(new Playback(song, w[1].equals("1"), Long.parseLong(w[2]), System.currentTimeMillis()));
            }
            default -> { }
        }
    }

    private synchronized void send(String... words) {
        try {
            commands.write((String.join("\t", words) + "\n").getBytes(StandardCharsets.UTF_8));
            commands.flush();
        } catch (IOException e) {
            logger.debug("The helper for Spotify is gone: {}", e.toString());
        }
    }

    @Override
    public void play() {
        send("play");
    }

    @Override
    public void pause() {
        send("pause");
    }

    @Override
    public void seek(long positionMs) {
        send("seek", "" + positionMs);
    }

    @Override
    public void start(Playback wanted) {
        Song s = wanted.song();
        send("start", s.albumId(), "" + s.number(), "" + wanted.positionAt(System.currentTimeMillis()), wanted.playing() ? "1" : "0", s.title(), s.album(), s.trackId());
    }

    @Override
    public void close() {
        closed = true;
        try {
            commands.close(); // the script ends
        } catch (IOException ignored) {
            // it is gone already
        }
        process.destroy();
    }
}
