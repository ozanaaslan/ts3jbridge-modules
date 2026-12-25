package com.github.ozanaaslan.ts3jbridge.chat;

import com.github.ozanaaslan.ts3jbridge.api.log.Logger;
import com.github.ozanaaslan.ts3jbridge.direct.Line;
import com.github.ozanaaslan.ts3jbridge.direct.Person;
import java.io.IOException;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * The direct, encrypted connections with people. The TeamSpeak server only sees who has the module and who wants to
 * connect:
 * <pre>
 *   hi, yo       I have the module
 *   invite       I agree to a direct connection
 *   ready        I still do, connect please
 *   no           I do not
 *   off          I do not have the module any more, or use the usual chat
 * </pre>
 * When both have agreed, the one with the smaller ID connects. A connection that ends is made again until one of them
 * leaves; messages wait for it.
 */
final class Talks {

    interface World {
        Optional<Person> find(String uid);

        void tell(Person to, String text);

        /** The user as this person knows them, {@link Person#uid()}. */
        String me(Person other);

        boolean trusts(Person who);

        boolean blocks(Person who);

        void expect(String id, Person who, Consumer<Line> handler);

        void refuse(String id, Person who);

        void connect(String id, Person who, Consumer<Line> handler);
    }

    /** Everything on the thread of the talks. */
    interface Listener {
        /** Something about this person is different: show it again. */
        void changed(Talk talk);

        /** Never the same message twice. */
        void received(Talk talk, byte[] message);

        void delivered(Talk talk, long id);
    }

    enum State {
        /** The usual chat. */
        NONE,
        /** The user has agreed, the other person not yet. */
        INVITED,
        /** The other person has agreed and the user has to decide. */
        ASKED,
        CONNECTING,
        OPEN,
        /** The other person shows another key than before. Nothing is sent. */
        CHANGED
    }

    /** One person. The fields may be read from any thread. */
    static final class Talk {
        final String uid;
        volatile Person who;
        volatile boolean has; // the module
        volatile State state = State.NONE;
        volatile Keys.Trust trust = Keys.Trust.NEW;
        volatile byte[] key;

        // thread of the talks
        boolean mine;
        boolean theirs;
        boolean declined;
        boolean again; // the user had agreed when one of the two went back to the usual chat
        boolean online = true;
        Wire wire;
        int tries;
        long next;
        final Map<Long, byte[]> waiting = new LinkedHashMap<>(); // until the other side has said that they arrived
        final Map<Long, Boolean> seen = new LinkedHashMap<>() {
            private static final long serialVersionUID = 1L;

            @Override
            protected boolean removeEldestEntry(Map.Entry<Long, Boolean> e) {
                return size() > 2000;
            }
        };

        Talk(Person who) {
            this.uid = who.uid();
            this.who = who;
        }

        /** Whether messages go this way and not through the server; also while the connection is interrupted. */
        boolean isDirect() {
            return state == State.OPEN || state == State.CONNECTING || state == State.CHANGED;
        }
    }

    private static final int MOST_WAITING = 500;

    private final World world;
    private final Keys keys;
    private final Listener listener;
    private final Logger log;
    private final ScheduledExecutorService worker;
    private final Map<String, Talk> talks = new ConcurrentHashMap<>();
    private boolean active = true; // thread of the talks

    Talks(World world, Keys keys, Listener listener, Logger log, ScheduledExecutorService worker) {
        this.world = world;
        this.keys = keys;
        this.listener = listener;
        this.log = log;
        this.worker = worker;
        worker.scheduleWithFixedDelay(() -> safely(this::look), 1, 1, TimeUnit.SECONDS);
    }

    private void safely(Runnable what) {
        try {
            what.run();
        } catch (RuntimeException | LinkageError e) {
            log.warn("Chat: {}", e.toString());
        }
    }

    void later(Runnable what) {
        try {
            worker.execute(() -> safely(what));
        } catch (RejectedExecutionException e) {
            // the module is off
        }
    }

    Talk get(String uid) {
        return talks.get(uid);
    }

    Collection<Talk> all() {
        return talks.values();
    }

    private Talk talk(Person who) {
        Talk t = talks.computeIfAbsent(who.uid(), uid -> new Talk(who));
        t.who = who;
        return t;
    }

    // ---- what the user does

    /**
     * Without this it is as if the user did not have the module: everybody is told so, and all messages go through the
     * server. With it again, the connections from before come back.
     */
    void activate(boolean on) {
        later(() -> {
            if (active == on) {
                return;
            }
            active = on;
            for (Talk t : talks.values()) {
                if (on) {
                    if (t.online && !world.blocks(t.who)) {
                        world.tell(t.who, "hi");
                        resume(t);
                    }
                    continue;
                }
                t.again |= t.mine;
                if (t.online) {
                    world.tell(t.who, "off");
                }
                leave(t);
            }
        });
    }

    private void resume(Talk t) {
        if (active && t.has && t.again) {
            agree(t);
        }
    }

    /** Asks whether this person has the module. */
    void greet(Person who) {
        later(() -> {
            if (active && !world.blocks(who) && !talk(who).has) {
                world.tell(who, "hi");
            }
        });
    }

    /** The user agrees to a direct connection. */
    void agree(Person who) {
        later(() -> agree(talk(who)));
    }

    private void agree(Talk t) {
        if (!active || t.mine || world.blocks(t.who)) {
            return;
        }
        t.mine = true;
        t.again = false;
        t.declined = false;
        world.expect("talk", t.who, line -> greeted(t, line, false));
        world.tell(t.who, "invite");
        t.next = 0;
        settle(t);
    }

    void decline(Person who) {
        later(() -> {
            Talk t = talk(who);
            t.declined = true;
            t.again = false;
            world.tell(who, "no");
            leave(t);
        });
    }

    /** Back to the chat through the server. */
    void leave(Person who) {
        later(() -> {
            Talk t = talk(who);
            t.again = false;
            world.tell(who, "no");
            leave(t);
        });
    }

    private void leave(Talk t) {
        t.mine = false;
        t.theirs = false;
        world.refuse("talk", t.who);
        hangUp(t);
        t.waiting.clear();
        settle(t);
    }

    /** The user believes the new key. */
    void acceptKey(Person who, boolean verified) {
        later(() -> {
            Talk t = talk(who);
            if (t.key != null) {
                keys.remember(t.uid, t.key, verified);
                t.trust = verified ? Keys.Trust.VERIFIED : Keys.Trust.KNOWN;
                if (t.wire != null) {
                    settle(t);
                    t.waiting.values().forEach(t.wire::send);
                } else {
                    t.next = 0;
                    settle(t);
                }
            }
        });
    }

    /** Sends a message with this number, now or as soon as there is a connection. */
    void send(Person who, long id, byte[] message) {
        later(() -> {
            Talk t = talk(who);
            if (t.waiting.size() >= MOST_WAITING) {
                log.warn("Too many messages wait for {}", who.name());
                return;
            }
            byte[] all = java.nio.ByteBuffer.allocate(9 + message.length).put((byte) 'M').putLong(id).put(message).array();
            t.waiting.put(id, all);
            if (t.wire != null && t.state == State.OPEN) {
                t.wire.send(all);
            }
        });
    }

    private static State state(Talk t) {
        if (t.mine && t.theirs) {
            return t.trust == Keys.Trust.CHANGED ? State.CHANGED : t.wire != null ? State.OPEN : State.CONNECTING;
        }
        return t.mine ? State.INVITED : t.theirs && !t.declined ? State.ASKED : State.NONE;
    }

    private void settle(Talk t) {
        t.state = state(t);
        listener.changed(t);
    }

    // ---- what arrives through the server

    void received(Person from, String text) {
        later(() -> {
            if (world.blocks(from)) {
                return;
            }
            switch (text) {
                case "hi", "yo" -> {
                    Talk t = talk(from);
                    if (text.equals("hi") && active) {
                        world.tell(from, "yo");
                    }
                    if (!t.has) {
                        t.has = true;
                        listener.changed(t);
                    }
                    resume(t);
                }
                case "off" -> {
                    Talk t = talks.get(from.uid());
                    if (t != null) {
                        t.has = false;
                        t.again |= t.mine;
                        leave(t);
                    }
                }
                case "invite", "ready" -> {
                    Talk t = talk(from);
                    t.has = true;
                    if (!active) {
                        world.tell(from, "off");
                        return;
                    }
                    boolean fresh = !t.theirs;
                    t.theirs = true;
                    if (text.equals("invite")) {
                        t.declined = false;
                    }
                    if (!t.mine && !t.declined && world.trusts(from)) {
                        agree(t);
                    } else if (t.mine && t.wire == null) {
                        if (calls(t)) {
                            t.next = 0;
                            call(t);
                        } else if (text.equals("invite")) {
                            world.tell(from, "ready");
                        }
                    }
                    if (fresh) {
                        settle(t);
                    }
                }
                case "no" -> {
                    Talk t = talks.get(from.uid());
                    if (t != null) {
                        t.again = false;
                        if (t.mine || t.theirs) {
                            leave(t);
                        }
                    }
                }
                default -> { }
            }
        });
    }

    // ---- connecting

    private boolean calls(Talk t) {
        return world.me(t.who).compareTo(t.uid) < 0;
    }

    private void call(Talk t) {
        long now = System.nanoTime();
        if (now < t.next && t.next != 0) {
            return;
        }
        t.next = now + TimeUnit.SECONDS.toNanos(Math.min(60, 8L << Math.min(t.tries++, 3)));
        world.connect("talk", t.who, line -> greeted(t, line, true));
    }

    private void look() {
        for (Talk t : talks.values()) {
            Optional<Person> there = world.find(t.uid);
            boolean came = there.isPresent() && !t.online;
            boolean went = there.isEmpty() && t.online;
            t.online = there.isPresent();
            there.ifPresent(p -> t.who = p);
            if (went) {
                t.has = false;
                hangUp(t);
                settle(t);
                continue;
            }
            if (t.online && world.blocks(t.who) && (t.mine || t.theirs)) {
                leave(t);
                continue;
            }
            if (came && active) {
                world.tell(t.who, t.mine ? "invite" : "hi");
                t.tries = 0;
                t.next = 0;
            }
            if (t.online && t.mine && t.theirs && t.wire == null && t.state != State.CHANGED && System.nanoTime() >= t.next) {
                if (calls(t)) {
                    call(t);
                } else {
                    world.tell(t.who, "ready");
                    t.next = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
                }
            }
        }
    }

    /** On a thread of its own. */
    private void greeted(Talk t, Line line, boolean caller) {
        try {
            Safe safe = Safe.open(line, keys.own(), caller, world.me(line.person()));
            later(() -> open(t, safe));
        } catch (IOException e) {
            log.warn("No safe connection with {}: {}", line.person().name(), e.getMessage());
        }
    }

    private void open(Talk t, Safe safe) {
        if (!t.mine) {
            safe.close();
            return;
        }
        t.theirs = true;
        t.key = safe.theirKey();
        t.trust = keys.check(t.uid, t.key);
        if (t.trust == Keys.Trust.NEW) {
            keys.remember(t.uid, t.key, false);
            t.trust = Keys.Trust.KNOWN;
        }
        hangUp(t);
        t.wire = new Wire(t, safe);
        t.tries = 0;
        log.info("Encrypted chat with {}{}", t.who.name(), t.trust == Keys.Trust.CHANGED ? ", but with another key than before" : "");
        settle(t);
        t.wire.start();
        if (t.trust != Keys.Trust.CHANGED) {
            t.waiting.values().forEach(t.wire::send);
        }
    }

    private void hangUp(Talk t) {
        Wire w = t.wire;
        t.wire = null;
        if (w != null) {
            w.safe.close();
        }
    }

    private final class Wire {
        final Talk talk;
        final Safe safe;
        final LinkedBlockingQueue<byte[]> out = new LinkedBlockingQueue<>();

        Wire(Talk talk, Safe safe) {
            this.talk = talk;
            this.safe = safe;
        }

        void send(byte[] message) {
            out.add(message);
        }

        void start() {
            daemon("chat-write", () -> {
                try {
                    while (talk.wire == this) {
                        byte[] m = out.poll(1, TimeUnit.SECONDS);
                        if (m != null) {
                            safe.write(m);
                        }
                    }
                } catch (IOException | InterruptedException e) {
                    later(this::lost);
                }
            });
            daemon("chat-read", () -> {
                try {
                    while (true) {
                        byte[] m = safe.read();
                        worker.submit(() -> safely(() -> got(m))).get(); // so that nobody can fill the memory
                    }
                } catch (Exception e) {
                    later(this::lost);
                }
            });
        }

        private void lost() {
            safe.close();
            if (talk.wire == this) {
                talk.wire = null;
                talk.next = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
                log.info("The connection with {} was interrupted", talk.who.name());
                settle(talk);
            }
        }

        private void got(byte[] m) {
            if (talk.wire != this || m.length < 9 || talk.state != State.OPEN) {
                return;
            }
            long id = java.nio.ByteBuffer.wrap(m).getLong(1);
            if (m[0] == 'R') {
                if (talk.waiting.remove(id) != null) {
                    listener.delivered(talk, id);
                }
            } else if (m[0] == 'M') {
                send(java.nio.ByteBuffer.allocate(9).put((byte) 'R').putLong(id).array());
                if (talk.seen.put(id, true) == null) {
                    listener.received(talk, java.util.Arrays.copyOfRange(m, 9, m.length));
                }
            }
        }
    }

    // ---- more connections with the same person, for files

    /** Gets connections from this person for this file, with the same key as the chat. */
    void expectFile(String id, Person who, Consumer<Line> handler) {
        world.expect(id, who, line -> file(line, false, handler));
    }

    void connectFile(String id, Person who, Consumer<Line> handler) {
        world.connect(id, who, line -> file(line, true, handler));
    }

    private void file(Line line, boolean caller, Consumer<Line> handler) {
        try {
            Safe safe = Safe.open(line, keys.own(), caller, world.me(line.person()));
            Talk t = talks.get(line.person().uid());
            if (t == null || t.trust == Keys.Trust.CHANGED || !java.util.Arrays.equals(t.key, safe.theirKey())) {
                safe.close();
                throw new IOException("Another key than in the chat");
            }
            handler.accept(safe);
        } catch (IOException e) {
            log.warn("No safe connection for a file: {}", e.getMessage());
        }
    }

    static Thread daemon(String name, Runnable what) {
        Thread t = new Thread(what, name);
        t.setDaemon(true);
        t.start();
        return t;
    }

    void close() {
        try {
            worker.submit(() -> safely(() -> talks.values().forEach(t -> {
                if (t.online && active) {
                    world.tell(t.who, "off");
                }
                hangUp(t);
            }))).get(3, TimeUnit.SECONDS);
        } catch (Exception e) {
            log.debug("The chat did not end in time: {}", e.toString());
        }
        worker.shutdownNow();
    }
}
