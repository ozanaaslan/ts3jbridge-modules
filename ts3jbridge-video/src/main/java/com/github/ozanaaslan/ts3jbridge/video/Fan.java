package com.github.ozanaaslan.ts3jbridge.video;

import com.github.ozanaaslan.ts3jbridge.direct.Person;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Gives a video to several people. Whoever is too slow gets fewer pictures instead of falling behind. It remembers
 * everything since the last whole picture, so newcomers see something at once, also if nothing moves. There can be a
 * second, smaller picture for some of them.
 *
 * <p>A piece is 'S', a number that goes up by one, when it was recorded in milliseconds, what it is (V picture, K whole picture, A sound, H the beginning of
 * the sound with the number 0), and the data.
 */
final class Fan {

    interface Line {
        void send(Person to, byte[] message);

        default void send(java.util.Collection<Person> to, byte[] message) {
            to.forEach(p -> send(p, message));
        }

        /** Bytes that wait to be sent. */
        long waiting(Person to);
    }

    static final int HEAD = 14;
    private static final long MOST_KEPT = 48 << 20;

    private static final class Receiver {
        final boolean modern;
        boolean needKey = true;
        boolean needHead = true;
        boolean begun;
        long given; // bytes
        long left; // pictures
        boolean wantsSmall;
        boolean small; // what they get now
        long last; // the number of the last picture they got

        Receiver(boolean modern) {
            this.modern = modern;
        }
    }

    /**
     * How it goes for one viewer: bytes that were sent and pictures that were left out, since they began to watch.
     *
     * @param small whether they are meant to get the smaller picture
     */
    record Flow(Person who, long sent, long left, long waiting, boolean small) {
        Flow(Person who, long sent, long left, long waiting) {
            this(who, sent, left, waiting, false);
        }
    }

    /** Everything since the last whole picture. */
    private static final class Group {
        final List<byte[]> pieces = new ArrayList<>();
        long kept;
        long most;

        void clear() {
            pieces.clear();
            kept = 0;
        }

        void add(byte[] piece, boolean key) {
            if (key) {
                clear();
            }
            if (key || !pieces.isEmpty()) {
                pieces.add(piece);
                kept += piece.length;
                if (kept > MOST_KEPT) {
                    clear();
                }
            }
        }

        boolean isEmpty() {
            return pieces.isEmpty();
        }
    }

    private final Line line;
    private final Map<Person, Receiver> people = new ConcurrentHashMap<>();
    private final Group large = new Group();
    private final Group small = new Group(); // empty if there is none
    private byte[] soundHead;
    private final Map<byte[], List<Person>> batch = new java.util.LinkedHashMap<>(); // the same array to several people

    Fan(Line line) {
        this.line = line;
    }

    static byte[] piece(long number, int recorded, char kind, byte[] data) {
        return ByteBuffer.allocate(HEAD + data.length).put((byte) 'S').putLong(number).putInt(recorded).put((byte) kind).put(data).array();
    }

    static long number(byte[] piece) {
        return ByteBuffer.wrap(piece).getLong(1);
    }

    static int recorded(byte[] piece) {
        return ByteBuffer.wrap(piece).getInt(9);
    }

    static char kind(byte[] piece) {
        return (char) piece[HEAD - 1];
    }

    static byte[] data(byte[] piece) {
        return Arrays.copyOfRange(piece, HEAD, piece.length);
    }

    /** Forgets everything, for another video. */
    synchronized void clear() {
        people.clear();
        large.clear();
        small.clear();
        soundHead = null;
    }

    /** @param kilobits of the video: about one second of it may wait for one person */
    synchronized void rate(int kilobits) {
        large.most = kilobits * 1000L / 8;
    }

    /** @param kilobits of the smaller picture, 0 if there is none any more */
    synchronized void rateSmall(int kilobits) {
        small.most = kilobits * 1000L / 8;
        if (kilobits == 0) {
            small.clear();
            people.values().forEach(r -> r.wantsSmall = false);
        }
    }

    /** They get it from its next whole picture on. */
    synchronized void small(Person who, boolean on) {
        Receiver r = people.get(who);
        if (r != null) {
            r.wantsSmall = on;
        }
    }

    synchronized boolean isSmall(Person who) {
        Receiver r = people.get(who);
        return r != null && (r.wantsSmall || r.small);
    }

    /** Whether somebody waits for a whole one, to change to it. */
    synchronized boolean waitsFor(boolean small) {
        return people.values().stream().anyMatch(r -> r.small != small && wantsSmall(r) == small);
    }

    /** The smaller one may not be there, or not yet. */
    private boolean wantsSmall(Receiver r) {
        return r.wantsSmall && !small.isEmpty();
    }

    private Group of(Receiver r) {
        return r.small ? small : large;
    }

    /** @param modern whether they know pieces, which earlier versions of the module do not */
    synchronized void add(Person who, boolean modern) {
        Receiver r = new Receiver(modern);
        people.put(who, r);
        if (!large.isEmpty() && line.waiting(who) + large.kept <= 2 * large.most) {
            catchUp(who, r);
            flush();
        }
    }

    synchronized boolean remove(Person who) {
        return people.remove(who) != null;
    }

    boolean has(Person who) {
        return people.containsKey(who);
    }

    List<Person> people() {
        return List.copyOf(people.keySet());
    }

    synchronized List<Flow> flows() {
        return people.entrySet().stream().map(e -> new Flow(e.getKey(), Math.max(0, e.getValue().given - line.waiting(e.getKey())), e.getValue().left, line.waiting(e.getKey()),
                e.getValue().wantsSmall))
                .toList();
    }

    private void give(Person who, Receiver r, byte[] piece) {
        byte[] m = piece;
        if (!r.modern) {
            m = new byte[piece.length - HEAD + 1];
            char kind = kind(piece);
            m[0] = (byte) (kind == 'V' || kind == 'K' ? 'V' : 'A');
            System.arraycopy(piece, HEAD, m, 1, m.length - 1);
        }
        r.given += m.length;
        batch.computeIfAbsent(m, x -> new ArrayList<>()).add(who);
    }

    private void flush() {
        batch.forEach((m, to) -> line.send(to, m));
        batch.clear();
    }

    private void catchUp(Person who, Receiver r) {
        of(r).pieces.forEach(p -> show(who, r, p));
        r.needKey = false;
        r.begun = true;
    }

    /** The smaller pictures have no numbers of their own, but viewers only take what has a higher number than the one before. */
    private void show(Person who, Receiver r, byte[] piece) {
        byte[] p = piece;
        if (r.small) {
            r.last = Math.max(r.last + 1, number(piece));
            if (r.last != number(piece)) {
                p = piece.clone();
                ByteBuffer.wrap(p).putLong(1, r.last);
            }
        } else {
            r.last = Math.max(r.last, number(piece));
        }
        give(who, r, p);
    }

    /** @param piece of the smaller picture, with the number of the last piece of all */
    synchronized void putSmall(byte[] piece) {
        picture(piece, kind(piece) == 'K', true);
        flush();
    }

    synchronized void put(byte[] piece) {
        switch (kind(piece)) {
            case 'V', 'K' -> picture(piece, kind(piece) == 'K', false);
            case 'H' -> soundHead = piece;
            case 'A' -> sound(piece);
            default -> { }
        }
        flush();
    }

    private void picture(byte[] piece, boolean key, boolean isSmall) {
        (isSmall ? small : large).add(piece, key);
        people.forEach((who, r) -> {
            long waiting = line.waiting(who);
            boolean wantsSmall = wantsSmall(r);
            if (r.small != wantsSmall) {
                if (key && isSmall == wantsSmall && waiting < (isSmall ? small.most : large.most / 2) && (isSmall || number(piece) > r.last)) {
                    r.small = isSmall;
                    r.needKey = false;
                    r.begun = true;
                    show(who, r, piece);
                    return;
                }
                if (wantsSmall) { // nothing more of the large one, so that the smaller one can begin soon
                    if (!isSmall && r.begun) {
                        r.left++;
                    }
                    return;
                }
            }
            if (r.small != isSmall) {
                return;
            }
            long most = of(r).most;
            if (waiting > most) {
                r.needKey = true; // too slow: leave out pictures instead of falling behind
            }
            if (!r.needKey || key && waiting < most / 2) {
                r.needKey = false;
                r.begun = true;
                show(who, r, piece);
            } else if (r.begun) { // before, it only waits for the first whole picture
                r.left++;
            }
        });
    }

    private void sound(byte[] piece) {
        people.forEach((who, r) -> {
            if (r.needHead) {
                if (soundHead == null) {
                    return;
                }
                r.needHead = false;
                give(who, r, soundHead);
            }
            if (line.waiting(who) < 2 * of(r).most) {
                give(who, r, piece);
            }
        });
    }

    /** Nothing moves, so no whole picture comes: who still needs one gets everything since the last. */
    synchronized void still() {
        people.forEach((who, r) -> {
            boolean wantsSmall = wantsSmall(r);
            Group g = wantsSmall ? small : large;
            boolean changes = r.small != wantsSmall && (wantsSmall || !large.isEmpty() && number(large.pieces.get(0)) > r.last);
            if ((r.needKey || changes) && !g.isEmpty() && line.waiting(who) < g.most / 2) {
                r.small = wantsSmall;
                catchUp(who, r);
            }
        });
        flush();
    }
}
