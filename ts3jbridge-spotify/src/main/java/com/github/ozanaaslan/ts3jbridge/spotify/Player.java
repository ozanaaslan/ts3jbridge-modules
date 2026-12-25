package com.github.ozanaaslan.ts3jbridge.spotify;

/** The Spotify app of this computer. */
interface Player extends AutoCloseable {

    interface Listener {
        /** Several times a second; null if Spotify is closed or has no song. */
        void playback(Playback now);

        /** The answer to {@link Player#start}: null if it worked, otherwise why not. */
        void started(String problem);
    }

    void play();

    void pause();

    void seek(long positionMs);

    void start(Playback wanted);

    @Override
    void close();
}
