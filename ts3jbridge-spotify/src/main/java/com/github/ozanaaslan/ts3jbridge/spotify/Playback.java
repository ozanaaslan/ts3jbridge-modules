package com.github.ozanaaslan.ts3jbridge.spotify;

/** What a player did at a certain moment. {@code time} is in milliseconds of this computer. */
record Playback(Song song, boolean playing, long positionMs, long time) {

    /** Where it must be by now. */
    long positionAt(long now) {
        long position = playing ? positionMs + Math.max(0, now - time) : positionMs;
        return song.lengthMs() > 0 ? Math.min(position, song.lengthMs()) : position;
    }
}
