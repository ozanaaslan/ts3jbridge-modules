package com.github.ozanaaslan.ts3jbridge.spotify;

import java.util.Optional;

/**
 * What the modules send each other: words separated by tabs, version first. Everything that arrives comes
 * from strangers and is checked here.
 */
record Message(Kind kind, Playback playback) {

    enum Kind {
        /** Who shares here? */
        ASK,
        /** What I hear. */
        STATE,
        /** I do not share any more. */
        OFF,
        /** I listen along with you. */
        JOIN,
        /** I do not listen along any more. */
        LEAVE
    }

    private static final String VERSION = "1";
    private static final int MAX_TEXT = 200;
    private static final long MAX_LENGTH = 24 * 3600 * 1000L;

    static String of(Kind kind) {
        return VERSION + "\t" + kind;
    }

    static String of(Playback p, long now) {
        Song s = p.song();
        return String.join("\t", VERSION, "STATE", p.playing() ? "1" : "0", "" + p.positionAt(now), "" + s.lengthMs(), "" + s.number(),
                s.albumId(), clean(s.title()), clean(s.artist()), clean(s.album())) + (s.trackId().isEmpty() ? "" : "\t" + s.trackId());
    }

    /** Empty for everything that is not completely as expected. */
    static Optional<Message> read(String text, long now) {
        String[] w = text.split("\t", -1);
        if (w.length < 2 || !w[0].equals(VERSION)) {
            return Optional.empty();
        }
        try {
            Kind kind = Kind.valueOf(w[1]);
            if (kind != Kind.STATE) {
                return w.length == 2 ? Optional.of(new Message(kind, null)) : Optional.empty();
            }
            if (w.length < 10 || w.length > 11 || !w[2].matches("[01]") || !w[6].matches("([A-Za-z0-9]{22})?") || clean(w[7]).isBlank()
                    || w.length == 11 && !w[10].matches("[A-Za-z0-9]{22}")) {
                return Optional.empty();
            }
            long length = number(w[4], MAX_LENGTH);
            Song song = new Song(w[6], (int) number(w[5], 9999), clean(w[7]), clean(w[8]), clean(w[9]), length, w.length == 11 ? w[10] : "");
            return Optional.of(new Message(kind, new Playback(song, w[2].equals("1"), number(w[3], length), now)));
        } catch (IllegalArgumentException wrong) {
            return Optional.empty();
        }
    }

    private static long number(String text, long max) {
        long n = Long.parseLong(text);
        if (n < 0 || n > max) {
            throw new IllegalArgumentException("out of range");
        }
        return n;
    }

    /** One line without control characters, not too long. */
    static String clean(String text) {
        String line = text.replaceAll("\\p{Cntrl}", " ");
        return line.length() > MAX_TEXT ? line.substring(0, MAX_TEXT) : line;
    }
}
