package com.github.ozanaaslan.ts3jbridge.files;

import com.github.ozanaaslan.ts3jbridge.direct.Line;
import com.github.ozanaaslan.ts3jbridge.direct.Person;
import java.nio.file.Path;

/** One file on its way to somebody or from somebody. The methods may be called from any thread. */
public final class Transfer {

    public enum State {
        /** Nobody has accepted yet. */
        OFFERED,
        /** Accepted, but there is no connection: it begins, was interrupted, or the other person is offline. */
        WAITING,
        RUNNING,
        /** By one of the two or both. */
        PAUSED,
        DONE,
        DECLINED,
        CANCELLED,
        FAILED;

        public boolean isOver() {
            return ordinal() >= DONE.ordinal();
        }
    }

    final Transfers all;
    final String id;
    final boolean sending;
    final String name;
    final long size;
    final String purpose;
    final String note;

    volatile Person who;
    volatile Path file;    // sending: the file; receiving: where it goes, or once done, where it is
    volatile long changed; // sending: when the file was last changed
    volatile State state = State.OFFERED;
    volatile boolean pausedHere;
    volatile boolean pausedThere;
    volatile long done;
    volatile double rate;
    volatile String problem = "";

    // only on the thread of Transfers
    Line line;
    boolean seen;
    boolean online = true;
    int tries;
    int damaged;
    long next;
    long before;

    Transfer(Transfers all, String id, boolean sending, Person who, String name, long size, String purpose, String note) {
        this.all = all;
        this.id = id;
        this.sending = sending;
        this.who = who;
        this.name = name;
        this.size = size;
        this.purpose = purpose;
        this.note = note;
    }

    String key() {
        return who.uid() + "|" + id;
    }

    /** The same for both people. */
    public String id() {
        return id;
    }

    public boolean isSending() {
        return sending;
    }

    /** The other person. */
    public Person person() {
        return who;
    }

    /** Without a path and without characters that are not allowed in file names. */
    public String name() {
        return name;
    }

    public long size() {
        return size;
    }

    public State state() {
        return state;
    }

    /** Bytes that have arrived. */
    public long done() {
        return done;
    }

    /** Bytes per second, 0 while nothing moves. */
    public double rate() {
        return state == State.RUNNING ? rate : 0;
    }

    /** What the offering module added, such as the message that the file belongs to. Written by the other person. */
    public String note() {
        return note;
    }

    /** What went wrong or what it waits for, for people; empty if there is nothing to say. */
    public String problem() {
        return problem;
    }

    public boolean isPausedHere() {
        return pausedHere;
    }

    /** The file: the user's own while sending; while receiving, only once it is done. Otherwise null. */
    public Path file() {
        return sending || state == State.DONE ? file : null;
    }

    /** Takes the offered file into this folder. This connects the two computers. */
    public void accept(Path folder) {
        all.accept(this, folder.resolve(name));
    }

    void acceptAs(Path target) {
        all.accept(this, target);
    }

    public void decline() {
        all.decline(this);
    }

    public void pause() {
        all.pause(this, true);
    }

    public void resume() {
        all.pause(this, false);
    }

    /** Ends it for both and deletes the part that has arrived. */
    public void cancel() {
        all.cancel(this);
    }
}
