package com.github.ozanaaslan.ts3jbridge.spotify;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** Songs from Windows, where Spotify tells the album, and from Linux, where it tells the track. */
class SongTest {

    private static final Song WINDOWS = new Song("a".repeat(22), 3, "Song", "Kim, Lou", "Album", 180_000);
    private static final Song LINUX = new Song("", 3, "Song", "Kim", "Album", 180_000, "t".repeat(22));

    @Test
    void isTheSameOnBothSystems() {
        assertTrue(WINDOWS.isSameAs(LINUX));
        assertTrue(LINUX.isSameAs(WINDOWS));
        assertFalse(LINUX.isSameAs(new Song("", 3, "Song", "Kim", "Album", 180_000, "u".repeat(22))));
        assertFalse(LINUX.isSameAs(new Song("", 4, "Song 2", "Kim", "Album", 180_000)));
        assertFalse(LINUX.isSameAs(null));
        assertTrue(WINDOWS.hasAlbum() && WINDOWS.canBeStarted());
        assertTrue(LINUX.canBeStarted());
        assertFalse(LINUX.hasAlbum());
    }

    @Test
    void theTrackTravelsAlong() {
        for (Song s : new Song[] {WINDOWS, LINUX}) {
            String text = Message.of(new Playback(s, true, 5000, 0), 0);
            assertEquals(s, Message.read(text, 0).orElseThrow().playback().song());
        }
        assertEquals(10, Message.of(new Playback(WINDOWS, true, 0, 0), 0).split("\t", -1).length, "older versions understand it");
        String text = Message.of(new Playback(LINUX, true, 0, 0), 0);
        assertTrue(Message.read(text + "\tmore", 0).isEmpty());
        assertTrue(Message.read(text.substring(0, text.length() - 1) + "/", 0).isEmpty());
    }
}
