package com.github.ozanaaslan.ts3jbridge.direct;

import java.io.IOException;

/**
 * A direct connection with one person, for a module that has asked both of them itself (see
 * {@link DirectModule#connect}). Reading and writing block; use one thread for each.
 */
public interface Line extends AutoCloseable {

    /** Who it is, as they are on the server now. */
    Person person();

    /** Waits while the other side cannot take more. At most {@link Circle#MAX_BYTES}. */
    void write(byte[] message) throws IOException;

    /** Waits for the next message; fails when the connection ends. */
    byte[] read() throws IOException;

    /**
     * Sends a small message that may get lost or overtake others, but never waits for them: for sound. At most about
     * 1100 bytes. May be called on any thread, and does not block.
     */
    default void send(byte[] small) throws IOException {
        throw new IOException("Not possible here");
    }

    /** Waits for the next {@link #send small message}, on a thread of its own; fails when the connection ends. */
    default byte[] receive() throws IOException {
        throw new IOException("Not possible here");
    }

    /** Ends it at once. What was not read yet by the other side is lost. */
    @Override
    void close();
}
