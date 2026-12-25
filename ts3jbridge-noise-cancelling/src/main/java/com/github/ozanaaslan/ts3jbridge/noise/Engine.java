package com.github.ozanaaslan.ts3jbridge.noise;

/** Removes noise from one voice. Keeps a memory, so every voice needs its own. */
interface Engine {

    /** 10 ms at 48 kHz. */
    int FRAME = 480;

    /** By how many samples the result is late. */
    int delay();

    /** Replaces the {@link #FRAME} samples, with values as in 16 bit sound. */
    void process(float[] samples);
}
