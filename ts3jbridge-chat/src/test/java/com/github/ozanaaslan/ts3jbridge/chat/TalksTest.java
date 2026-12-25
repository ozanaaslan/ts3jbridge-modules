package com.github.ozanaaslan.ts3jbridge.chat;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.ozanaaslan.ts3jbridge.api.log.Logger;
import com.github.ozanaaslan.ts3jbridge.chat.Talks.State;
import com.github.ozanaaslan.ts3jbridge.direct.Line;
import com.github.ozanaaslan.ts3jbridge.direct.Person;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Two people in one process; everything on the wire and through the server can be looked at. */
class TalksTest {

    private static final Logger LOG = (Logger) Proxy.newProxyInstance(Logger.class.getClassLoader(), new Class<?>[] {Logger.class}, (p, m, a) -> null);

    private final Map<String, Peer> peers = new ConcurrentHashMap<>();
    private final List<String> server = new CopyOnWriteArrayList<>();
    private final List<byte[]> network = new CopyOnWriteArrayList<>();
    private final List<Pipe> pipes = new CopyOnWriteArrayList<>();

    private final class Pipe implements Line {
        final Person who;
        final BlockingQueue<byte[]> in = new LinkedBlockingQueue<>();
        volatile boolean closed;
        Pipe other;

        Pipe(Person who) {
            this.who = who;
        }

        @Override
        public Person person() {
            return who;
        }

        @Override
        public void write(byte[] m) throws IOException {
            if (closed) {
                throw new IOException("closed");
            }
            network.add(m.clone());
            other.in.add(m.clone());
        }

        @Override
        public byte[] read() throws IOException {
            try {
                while (!closed) {
                    byte[] m = in.poll(10, TimeUnit.MILLISECONDS);
                    if (m != null) {
                        return m;
                    }
                }
            } catch (InterruptedException e) {
                throw new IOException(e);
            }
            throw new IOException("closed");
        }

        @Override
        public void close() {
            closed = true;
            other.closed = true;
        }
    }

    private Pipe[] pair(String a, String b) {
        Pipe toB = new Pipe(person(b));
        Pipe toA = new Pipe(person(a));
        toB.other = toA;
        toA.other = toB;
        pipes.add(toB);
        return new Pipe[] {toB, toA};
    }

    private static Person person(String uid) {
        return new Person(1, uid.hashCode(), uid, uid);
    }

    private final class Peer implements Talks.World, Talks.Listener {
        final String name;
        final Map<String, String> store;
        final Map<String, Consumer<Line>> doors = new ConcurrentHashMap<>();
        final List<String> got = new CopyOnWriteArrayList<>();
        final List<Long> arrived = new CopyOnWriteArrayList<>();
        volatile boolean trusts;
        volatile boolean online = true;
        final Talks talks;
        final Keys keys;

        Peer(String name, Map<String, String> store, Safe.Identity identity) {
            this.name = name;
            this.store = store;
            keys = new Keys(identity, store::get, store::put);
            talks = new Talks(this, keys, this, LOG, Executors.newSingleThreadScheduledExecutor());
            peers.put(name, this);
        }

        Peer(String name) {
            this(name, new ConcurrentHashMap<>(), Safe.Identity.create());
        }

        State with(String other) {
            Talks.Talk t = talks.get(other);
            return t == null ? State.NONE : t.state;
        }

        void say(String to, long id, String text) {
            talks.send(person(to), id, text.getBytes());
        }

        @Override
        public Optional<Person> find(String uid) {
            Peer p = peers.get(uid);
            return online && p != null && p.online ? Optional.of(person(uid)) : Optional.empty();
        }

        @Override
        public void tell(Person to, String text) {
            server.add(text);
            find(to.uid()).ifPresent(p -> peers.get(p.uid()).talks.received(person(name), text));
        }

        @Override
        public String me(Person other) {
            return name;
        }

        @Override
        public boolean trusts(Person who) {
            return trusts;
        }

        @Override
        public boolean blocks(Person who) {
            return false;
        }

        @Override
        public void expect(String id, Person who, Consumer<Line> handler) {
            doors.put(who.uid() + id, handler);
        }

        @Override
        public void refuse(String id, Person who) {
            doors.remove(who.uid() + id);
        }

        @Override
        public void connect(String id, Person who, Consumer<Line> handler) {
            Consumer<Line> door = peers.get(who.uid()).doors.get(name + id);
            if (door != null) {
                Pipe[] p = pair(name, who.uid());
                new Thread(() -> handler.accept(p[0])).start();
                new Thread(() -> door.accept(p[1])).start();
            }
        }

        @Override
        public void changed(Talks.Talk talk) {}

        @Override
        public void received(Talks.Talk talk, byte[] message) {
            got.add(new String(message));
        }

        @Override
        public void delivered(Talks.Talk talk, long id) {
            arrived.add(id);
        }
    }

    @AfterEach
    void stop() {
        peers.values().forEach(p -> p.talks.close());
    }

    private static void until(BooleanSupplier what) throws InterruptedException {
        for (int i = 0; i < 1200 && !what.getAsBoolean(); i++) {
            Thread.sleep(10);
        }
        assertTrue(what.getAsBoolean());
    }

    @Test
    void bothHaveToAgreeAndNothingIsReadable() throws Exception {
        Peer a = new Peer("a");
        Peer b = new Peer("b");
        a.talks.greet(person("b"));
        until(() -> a.talks.get("b") != null && a.talks.get("b").has && b.talks.get("a") != null && b.talks.get("a").has);
        b.talks.agree(person("a"));
        until(() -> a.with("b") == State.ASKED && b.with("a") == State.INVITED);
        Thread.sleep(1200);
        assertEquals(0, pipes.size());
        a.talks.agree(person("b"));
        until(() -> a.with("b") == State.OPEN && b.with("a") == State.OPEN);
        a.say("b", 1, "secret words");
        b.say("a", 2, "other words");
        until(() -> b.got.equals(List.of("secret words")) && a.got.equals(List.of("other words")) && a.arrived.equals(List.of(1L)));
        assertTrue(server.stream().allMatch(t -> t.matches("hi|yo|invite|ready")), server.toString());
        assertTrue(network.stream().noneMatch(m -> new String(m, java.nio.charset.StandardCharsets.ISO_8859_1).contains("words")));
        assertEquals(a.keys.number(a.talks.get("b").key), b.keys.number(b.talks.get("a").key));
        assertTrue(a.keys.number(a.talks.get("b").key).matches("(\\d{5} ){7}\\d{5}"));
        b.talks.leave(person("a"));
        until(() -> a.with("b") == State.NONE && b.with("a") == State.NONE);
    }

    @Test
    void messagesSurviveAnInterruptionOnce() throws Exception {
        Peer a = new Peer("a");
        Peer b = new Peer("b");
        b.trusts = true;
        a.talks.agree(person("b"));
        until(() -> a.with("b") == State.OPEN && b.with("a") == State.OPEN);
        a.say("b", 1, "one");
        until(() -> b.got.size() == 1);
        pipes.get(0).close();
        until(() -> a.with("b") == State.CONNECTING);
        a.say("b", 2, "two");
        b.say("a", 3, "three");
        until(() -> b.got.size() == 2 && a.got.size() == 1 && a.arrived.size() == 2);
        assertEquals(List.of("one", "two"), b.got);
        b.online = false;
        until(() -> a.with("b") == State.CONNECTING);
        a.say("b", 4, "four");
        Thread.sleep(300);
        b.online = true;
        until(() -> b.got.size() == 3);
        assertEquals("four", b.got.get(2));
    }

    @Test
    void decliningIsRespected() throws Exception {
        Peer a = new Peer("a");
        Peer b = new Peer("b");
        a.talks.agree(person("b"));
        until(() -> b.with("a") == State.ASKED);
        b.talks.decline(person("a"));
        until(() -> a.with("b") == State.NONE && b.with("a") == State.NONE);
        assertEquals(0, pipes.size());
    }

    @Test
    void theUsualChatEndsItForBothUntilItIsWantedAgain() throws Exception {
        Peer a = new Peer("a");
        Peer b = new Peer("b");
        a.talks.greet(person("b"));
        until(() -> a.talks.get("b") != null && a.talks.get("b").has && b.talks.get("a").has);
        a.talks.agree(person("b"));
        until(() -> b.with("a") == State.ASKED);
        b.talks.agree(person("a"));
        until(() -> a.with("b") == State.OPEN && b.with("a") == State.OPEN);
        int before = pipes.size();
        a.talks.activate(false);
        until(() -> a.with("b") == State.NONE && b.with("a") == State.NONE && !b.talks.get("a").has);
        b.talks.greet(person("a"));
        b.talks.agree(person("a")); // even if they try
        Thread.sleep(1500);
        assertFalse(a.talks.get("b").isDirect() || b.talks.get("a").isDirect() || b.talks.get("a").has);
        assertEquals(before, pipes.size());
        a.talks.activate(true);
        until(() -> a.with("b") == State.OPEN && b.with("a") == State.OPEN);
        // both go back to it, one after the other; the first one alone brings nothing
        a.talks.activate(false);
        b.talks.activate(false);
        until(() -> !a.talks.get("b").has);
        a.talks.activate(true);
        Thread.sleep(300);
        assertFalse(a.talks.get("b").has || a.with("b") != State.NONE);
        b.talks.activate(true);
        until(() -> a.with("b") == State.OPEN && b.with("a") == State.OPEN);
        // who has ended the connection is not connected again by that
        b.talks.leave(person("a"));
        until(() -> a.with("b") == State.NONE && b.with("a") == State.NONE);
        a.talks.activate(false);
        until(() -> !b.talks.get("a").has);
        a.talks.activate(true);
        until(() -> b.talks.get("a").has);
        Thread.sleep(300);
        assertTrue(a.with("b") == State.NONE && b.with("a") == State.NONE);
    }

    @Test
    void anotherKeyStopsEverything() throws Exception {
        Peer a = new Peer("a");
        Peer b = new Peer("b");
        b.trusts = true;
        a.talks.agree(person("b"));
        until(() -> a.with("b") == State.OPEN);
        b.talks.close();
        until(() -> a.with("b") == State.NONE);
        Peer eve = new Peer("b"); // says it is b
        eve.trusts = true;
        a.talks.agree(person("b"));
        until(() -> a.with("b") == State.CHANGED);
        a.say("b", 1, "not for you");
        eve.say("a", 2, "believe me");
        Thread.sleep(500);
        assertTrue(eve.got.isEmpty() && a.got.isEmpty());
        a.talks.acceptKey(person("b"), true); // the user knows that b has a new computer
        until(() -> eve.got.size() == 1);
        assertEquals(Keys.Trust.VERIFIED, a.talks.get("b").trust);
    }

    @Test
    void filesNeedTheSameKey() throws Exception {
        Peer a = new Peer("a");
        Peer b = new Peer("b");
        b.trusts = true;
        a.talks.agree(person("b"));
        until(() -> a.with("b") == State.OPEN && b.with("a") == State.OPEN);
        CompletableFuture<Line> there = new CompletableFuture<>();
        CompletableFuture<Line> here = new CompletableFuture<>();
        a.talks.expectFile("f1", person("b"), there::complete);
        b.talks.connectFile("f1", person("a"), here::complete);
        there.get(5, TimeUnit.SECONDS).write(new byte[100_000]);
        assertArrayEquals(new byte[100_000], here.get(5, TimeUnit.SECONDS).read());
        CompletableFuture<Line> bad = new CompletableFuture<>();
        a.talks.expectFile("f2", person("b"), bad::complete);
        Pipe[] p = pair("a", "b");
        new Thread(() -> a.doors.get("bf2").accept(p[0])).start();
        try {
            Safe.open(p[1], Safe.Identity.create(), true, "b");
        } catch (IOException e) {
            // may be closed already
        }
        Thread.sleep(300);
        assertFalse(bad.isDone());
        assertTrue(p[0].closed);
    }

    @Test
    void somebodyInBetweenIsNoticed() throws Exception {
        Safe.Identity a = Safe.Identity.create();
        Safe.Identity b = Safe.Identity.create();
        Safe[] good = open(pair("a", "b"), a, b, "a", "b");
        good[0].write("x".getBytes());
        assertEquals("x", new String(good[1].read()));
        good[0].write("y".getBytes());
        byte[] m = pipes.get(0).other.in.take();
        m[3] ^= 1;
        pipes.get(0).other.in.add(m);
        assertThrows(IOException.class, good[1]::read);
        // a message that is repeated
        Safe[] again = open(pair("a", "b"), a, b, "a", "b");
        again[0].write("x".getBytes());
        byte[] copy = pipes.get(1).other.in.peek().clone();
        again[1].read();
        pipes.get(1).other.in.add(copy);
        assertThrows(IOException.class, again[1]::read);
        // the greeting of a with the fresh key of another connection
        Pipe[] p = pair("a", "b");
        CompletableFuture<Boolean> failed = new CompletableFuture<>();
        new Thread(() -> {
            try {
                Safe.open(p[1], b, false, "b");
                failed.complete(false);
            } catch (IOException e) {
                failed.complete(true);
            }
        }).start();
        byte[] hello = p[0].read();
        System.arraycopy(Safe.Identity.create().open().getEncoded(), 0, hello, 44, 44); // somebody else's name on it
        p[0].write(hello);
        p[0].write(new byte[80]);
        assertTrue(failed.get(5, TimeUnit.SECONDS));
        // the two think they talk to other people
        assertThrows(Exception.class, () -> open(pair("a", "b"), a, b, "a", "c"));
        Keys ka = new Keys(a, n -> null, (n, v) -> {});
        assertNotEquals(ka.number(b.open().getEncoded()), ka.number(Safe.Identity.create().open().getEncoded()));
        Safe.Identity copyOfA = Safe.Identity.load(a.save());
        assertEquals(a.open(), copyOfA.open());
        open(pair("a", "b"), copyOfA, b, "a", "b");
    }

    private static Safe[] open(Pipe[] p, Safe.Identity a, Safe.Identity b, String nameA, String nameB) throws Exception {
        CompletableFuture<Safe> other = CompletableFuture.supplyAsync(() -> {
            try {
                return Safe.open(p[1], b, false, nameB);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        });
        Safe mine = Safe.open(p[0], a, true, nameA);
        return new Safe[] {mine, other.get(5, TimeUnit.SECONDS)};
    }
}
