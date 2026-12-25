package com.github.ozanaaslan.ts3jbridge.video;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * A screen or window the user picks in the dialog of a Wayland desktop. The permission lasts as long as the helper
 * runs, so close it as soon as nobody needs it. It also ends when TeamSpeak does.
 */
final class Cast implements AutoCloseable {

    /** The source that stands for "ask the user". */
    static final String ASK = "cast:";

    private final Process process;
    private volatile Source source;
    private volatile long since;
    private volatile String place;

    /** @param rate pictures a second: the desktop does not make more, that costs its graphics card a lot */
    Cast(Tools tools, int rate) throws IOException {
        process = new ProcessBuilder(tools.cast.toString(), String.valueOf(rate)).redirectError(ProcessBuilder.Redirect.DISCARD).start();
    }

    /** Waits for the user. Null if nothing was picked. */
    Source await() throws IOException {
        BufferedReader in = process.inputReader(StandardCharsets.UTF_8); // stays open: the helper lives on
        String line = in.readLine();
        String[] f = line == null ? new String[] {"cancelled"} : line.split("\t");
        if (f[0].equals("failed")) {
            throw new IOException(f.length > 1 ? f[1] : "unknown");
        }
        if (!f[0].equals("ready")) {
            return null;
        }
        since = System.nanoTime();
        place = f.length > 5 ? f[5] : null;
        source = new Source(f[3].equals("window") ? Source.Kind.WINDOW : Source.Kind.SCREEN, ASK + f[4], 0, Integer.parseInt(f[1]), Integer.parseInt(f[2]), "", null);
        return source;
    }

    /** Where a picked screen is: x, y, width and height on the desktop, with commas; null if it does not say. */
    String place() {
        return place;
    }

    boolean is(Source other) {
        return source != null && source.id().equals(other.id());
    }

    /** Whether it was picked long ago, but is still not used. */
    boolean isForgotten(long seconds) {
        return source != null && System.nanoTime() - since > seconds * 1_000_000_000L;
    }

    void rate(int pictures) {
        try {
            process.getOutputStream().write(("rate " + pictures + "\n").getBytes(StandardCharsets.US_ASCII));
            process.getOutputStream().flush();
        } catch (IOException e) {
            // it ended; the recording notices
        }
    }

    @Override
    public void close() {
        Tools.end(process);
        if (source != null) {
            try {
                java.nio.file.Files.deleteIfExists(java.nio.file.Path.of(source.id().substring(ASK.length())));
            } catch (IOException e) {
                // only an empty name in a folder that is emptied at logout
            }
        }
    }
}
