package com.github.ozanaaslan.ts3jbridge.direct;

import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * The people of one channel who do one thing together over direct connections. Not everybody has to be connected
 * with everybody: pass on what others should know too. Everything that arrives comes from people the user trusts
 * with the IP address, not with more: check it.
 *
 * <p>Handlers run one after the other on a thread of the module Direct connections. Set the ones for data and for
 * joining both: what arrives waits for them.
 */
public interface Circle extends AutoCloseable {

    /** The largest message. */
    int MAX_BYTES = 32 << 20;

    long server();

    long channel();

    /** Offers it to everybody in the channel, also to those who come later. Asks the user first. */
    void offer();

    /**
     * These people do not get the user's offer, and lose it if they have it; asked again every second. They can still
     * offer something themselves. Do not send them anything either. People blocked in TeamSpeak never get anything.
     */
    Circle hideFrom(Predicate<Person> people);

    boolean isOffering();

    /** Ends the offer; who is connected stays connected. */
    void withdraw();

    /** How many bytes still wait to be sent to this person. If this grows, send less. */
    long waiting(Person to);

    /** Asks the user again about people who offer this already, and were declined before. */
    void ask();

    /** Who is connected. */
    List<Person> people();

    void send(byte[] data);

    void send(Person to, byte[] data);

    /** The same to several people. */
    default void send(java.util.Collection<Person> to, byte[] data) {
        to.forEach(p -> send(p, data));
    }

    /** Whether what goes to several people is uploaded only once, because a server passes it on. */
    default boolean once() {
        return false;
    }

    Circle onData(BiConsumer<Person, byte[]> handler);

    /** Somebody was connected: send them what they need to begin. */
    Circle onJoin(Consumer<Person> handler);

    /** Somebody came or went, or the offer began or ended. */
    Circle onChange(Runnable handler);

    /** Ends the connections and the offer. */
    @Override
    void close();
}
