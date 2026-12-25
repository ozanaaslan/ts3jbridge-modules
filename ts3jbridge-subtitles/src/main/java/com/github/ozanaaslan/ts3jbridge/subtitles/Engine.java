package com.github.ozanaaslan.ts3jbridge.subtitles;

/** Turns speech into text. All calls come from one thread. */
interface Engine extends AutoCloseable {

    /** What the engines expect: one channel, values from -1 to 1. */
    int SAMPLE_RATE = 16_000;

    /** For one person. */
    Phrase phrase();

    @Override
    void close();

    /** What one person says from the first word to a pause. */
    interface Phrase extends AutoCloseable {

        void add(float[] samples);

        /** The text so far. May take a while, so it is only called when no sound is waiting. */
        String soFar();

        /** The pause is there: the final text. The next sound begins a new phrase. */
        String finish();

        @Override
        void close();
    }
}
