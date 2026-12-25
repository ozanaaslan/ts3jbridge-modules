package com.github.ozanaaslan.ts3jbridge.spotify;

/**
 * @param albumId Spotify's address of the album, empty if unknown. Spotify tells only this one on Windows
 * @param trackId Spotify's address of the song, empty if unknown. Spotify tells only this one on Linux
 */
record Song(String albumId, int number, String title, String artist, String album, long lengthMs, String trackId) {

    Song(String albumId, int number, String title, String artist, String album, long lengthMs) {
        this(albumId, number, title, artist, album, lengthMs, "");
    }

    /** Whether at least somebody can. */
    boolean canBeStarted() {
        return hasAlbum() || !trackId.isEmpty();
    }

    boolean hasAlbum() {
        return !albumId.isEmpty() && number > 0;
    }

    /** Whether it is the same recording, also if the two sides know different addresses. */
    boolean isSameAs(Song other) {
        if (other == null) {
            return false;
        }
        if (!trackId.isEmpty() && !other.trackId.isEmpty()) {
            return trackId.equals(other.trackId);
        }
        return title.equals(other.title) && firstArtist().equals(other.firstArtist()) && album.equals(other.album);
    }

    /** Not every system names all of them. */
    private String firstArtist() {
        return artist.split(",", 2)[0].strip();
    }

    String label() {
        return artist.isEmpty() ? title : artist + " \u2013 " + title;
    }
}
