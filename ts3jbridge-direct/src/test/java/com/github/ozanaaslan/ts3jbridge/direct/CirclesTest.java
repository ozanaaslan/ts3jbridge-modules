package com.github.ozanaaslan.ts3jbridge.direct;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.ozanaaslan.ts3jbridge.api.log.Logger;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Several users in one process with real iroh connections on this computer, without any server. */
class CirclesTest {

    private static final Logger LOG = (Logger) Proxy.newProxyInstance(Logger.class.getClassLoader(), new Class<?>[] {Logger.class}, (p, m, a) -> null);

    private final Map<Integer, Peer> peers = new ConcurrentHashMap<>();
    private final List<String> posted = new CopyOnWriteArrayList<>();

    private final class Peer implements Circles.Post, Circles.User {
        final int id;
        volatile long channel = 9;
        final List<Consumer<Boolean>> questions = new CopyOnWriteArrayList<>();
        final List<String> got = new CopyOnWriteArrayList<>();
        volatile boolean trusts;
        volatile int blocked;
        volatile Circle circle;
        volatile Net net;
        volatile byte[] last;
        final Circles circles;

        Peer(int id) {
            this.id = id;
            circles = new Circles(this, this, () -> net = new Net(false), LOG, Executors.newSingleThreadScheduledExecutor());
            circles.register("board", new Circles.Kind("a board", this::use));
            peers.put(id, this);
        }

        void use(Circle c) {
            circle = c;
            c.onData((p, d) -> {
                last = d;
                got.add(p.name() + ":" + (d.length < 100 ? new String(d) : d.length));
            }).onJoin(p -> c.send(p, ("hello from " + id).getBytes()));
        }

        Person person() {
            return new Person(1, id, "uid" + id, "P" + id);
        }

        void open() {
            use(circles.circle("board", 1, channel));
        }

        @Override
        public long channel(long server) {
            return channel;
        }

        @Override
        public List<Person> here(long server) {
            return peers.values().stream().filter(p -> p != this && p.channel == channel).map(Peer::person).toList();
        }

        @Override
        public int me(long server) {
            return id;
        }

        @Override
        public void toChannel(long server, String text) {
            here(1).forEach(p -> toPerson(p, text));
        }

        @Override
        public void toPerson(Person to, String text) {
            posted.add(id + ">" + to.id() + " " + text);
            peers.get(to.id()).circles.received(person(), text);
        }

        @Override
        public void trust(Person who, String what, Consumer<Boolean> answer) {
            questions.add(answer);
        }

        @Override
        public void share(String what, Consumer<Boolean> answer) {
            answer.accept(true);
        }

        @Override
        public void forget(Person who, String what) {
            questions.clear();
        }

        @Override
        public boolean trusts(Person who) {
            return trusts;
        }

        @Override
        public boolean blocks(Person who) {
            return who.id() == blocked;
        }
    }

    @AfterEach
    void stop() {
        peers.values().forEach(p -> p.circles.close());
    }

    private static void until(BooleanSupplier what) throws InterruptedException {
        for (int i = 0; i < 1000 && !what.getAsBoolean(); i++) {
            Thread.sleep(10);
        }
        assertTrue(what.getAsBoolean());
    }

    @Test
    void connectsOnePersonInAnotherChannel() throws Exception {
        Peer a = new Peer(1);
        Peer b = new Peer(2);
        Peer c = new Peer(3);
        b.channel = 4;
        java.util.concurrent.BlockingQueue<Line> at = new java.util.concurrent.LinkedBlockingQueue<>();
        a.circles.expect("file", "f1", b.person(), at::add);
        c.circles.connect("file", "f1", a.person(), at::add); // not the one it was offered to
        b.circles.connect("file", "f2", a.person(), at::add); // nor this one
        Thread.sleep(700);
        assertEquals(0, at.size());
        assertEquals(null, a.net); // it did not even begin
        java.util.concurrent.BlockingQueue<Line> bt = new java.util.concurrent.LinkedBlockingQueue<>();
        b.circles.connect("file", "f1", new Person(1, 1, "uid1", "A"), bt::add);
        Line there = at.poll(10, java.util.concurrent.TimeUnit.SECONDS);
        Line here = bt.poll(10, java.util.concurrent.TimeUnit.SECONDS);
        assertEquals("uid2", there.person().uid());
        there.write(new byte[300_000]);
        assertEquals(300_000, here.read().length);
        here.write("ok".getBytes());
        assertEquals("ok", new String(there.read()));
        for (int i = 0; i < 50; i++) {
            here.send(new byte[1000]);
        }
        assertEquals(1000, there.receive().length);
        there.send("back".getBytes());
        assertEquals("back", new String(here.receive()));
        here.close();
        org.junit.jupiter.api.Assertions.assertThrows(java.io.IOException.class, there::read);
        there.close();
        a.circles.refuse("file", "f1", b.person());
        b.circles.connect("file", "f1", a.person(), bt::add);
        Thread.sleep(500);
        assertEquals(0, bt.size());
        a.blocked = 2;
        a.circles.expect("file", "f1", b.person(), at::add);
        b.circles.connect("file", "f1", a.person(), bt::add);
        Thread.sleep(500);
        assertEquals(0, bt.size() + at.size());
    }

    @Test
    void nothingHappensBeforeSomebodyAgrees() throws Exception {
        Peer a = new Peer(1);
        Peer b = new Peer(2);
        a.open();
        a.circle.offer();
        until(() -> b.questions.size() == 1);
        Thread.sleep(1300);
        assertEquals(null, a.net);
        assertEquals(null, b.net);
        assertTrue(posted.stream().noneMatch(t -> t.contains("yes")), posted.toString());
        b.questions.get(0).accept(false);
        b.circles.received(a.person(), "offer|board|9");
        Thread.sleep(200);
        assertEquals(1, b.questions.size()); // not again after a no
        b.open(); // but if the user opens it
        b.circle.ask();
        until(() -> b.questions.size() == 2);
        b.questions.get(1).accept(true);
        until(() -> a.got.contains("P2:hello from 2") && b.got.contains("P1:hello from 1"));
        byte[] big = new byte[5_000_000];
        new java.util.Random(1).nextBytes(big);
        a.circle.send(big);
        until(() -> b.got.contains("P1:5000000"));
        assertArrayEquals(big, b.last);
    }

    @Test
    void whoComesLaterIsAskedAndWhoLeavesIsCutOff() throws Exception {
        Peer a = new Peer(1);
        a.open();
        a.circle.offer();
        until(() -> a.circle.isOffering());
        Peer b = new Peer(2);
        b.trusts = true;
        until(() -> a.circle.people().size() == 1 && b.circle != null && b.circle.people().size() == 1);
        b.channel = 10;
        until(() -> a.circle.people().isEmpty() && b.circle.people().isEmpty());
        assertTrue(a.circle.isOffering());
        a.channel = 11;
        until(() -> !a.circle.isOffering());
    }

    @Test
    void blockedAndLeftOutPeopleLearnNothing() throws Exception {
        Peer a = new Peer(1);
        Peer b = new Peer(2);
        Peer c = new Peer(3);
        Peer d = new Peer(4);
        b.trusts = c.trusts = d.trusts = true;
        a.blocked = 2;
        java.util.concurrent.atomic.AtomicInteger out = new java.util.concurrent.atomic.AtomicInteger(3);
        a.open();
        a.circle.hideFrom(p -> p.id() == out.get());
        a.circle.offer();
        until(() -> a.circle.people().size() == 1);
        assertEquals(4, a.circle.people().get(0).id());
        b.circles.received(a.person(), "offer|board|9"); // knows it from elsewhere, answers yes
        c.circles.received(a.person(), "offer|board|9");
        Thread.sleep(1500);
        assertEquals(1, a.circle.people().size());
        assertTrue(posted.stream().noneMatch(t -> t.startsWith("1>2 ") || t.startsWith("1>3 offer")), posted.toString());
        out.set(0); // let in again
        until(() -> posted.contains("1>3 offer|board|9"));
        until(() -> a.circle.people().size() == 2);
        a.blocked = 4; // while connected
        until(() -> a.circle.people().stream().noneMatch(p -> p.id() == 4));
        out.set(3);
        until(() -> posted.contains("1>3 stop|board|9"));
    }

    @Test
    void aQuestionGoesAwayWithTheModuleThatNeedsIt() throws Exception {
        Peer a = new Peer(1);
        Peer b = new Peer(2);
        a.open();
        a.circle.offer();
        until(() -> b.questions.size() == 1);
        b.circles.unregister("board");
        until(() -> b.questions.isEmpty());
    }

    @Test
    void theUidOfTheClientIsFound() {
        assertEquals("a/b/c+d=", new Person(1, 2, "x/y/z=/a/b/c+d=", "").clientUid());
        assertEquals("serveradmin", new Person(1, 2, "x/y/z=/serveradmin", "").clientUid());
    }

    @Test
    void bothOfferAtOnce() throws Exception {
        Peer a = new Peer(1);
        Peer b = new Peer(2);
        a.open();
        b.open();
        a.circle.offer();
        b.circle.offer();
        until(() -> a.circle.people().size() == 1 && b.circle.people().size() == 1);
        Thread.sleep(500);
        assertEquals(1, posted.stream().filter(t -> t.contains("yes|")).count());
        a.circle.send("x".getBytes());
        until(() -> b.got.contains("P1:x"));
    }

    @Test
    void strangersGetNothing() throws Exception {
        Peer a = new Peer(1);
        Peer b = new Peer(2);
        b.trusts = true;
        a.open();
        a.circle.offer();
        until(() -> a.circle.people().size() == 1);
        String yes = posted.stream().filter(t -> t.contains("yes|")).findFirst().orElseThrow();
        String[] p = yes.split("\\|");
        try (Net stranger = new Net(false)) {
            for (String secret : List.of("0".repeat(32), p[3])) { // a wrong one, and one that was used
                Net.Pipe pipe = stranger.dial(p[4]);
                pipe.write(secret.getBytes());
                List<String> ended = new ArrayList<>();
                try {
                    pipe.read(100);
                } catch (java.io.IOException e) {
                    ended.add("closed");
                }
                assertEquals(1, ended.size());
            }
        }
        assertEquals(1, b.circle.people().size());
        Peer c = new Peer(3);
        c.channel = 10; // not here
        b.circles.received(c.person(), "offer|board|9");
        a.circles.received(c.person(), "yes|board|9|" + p[3] + "|" + p[4]);
        Thread.sleep(300);
        assertFalse(posted.stream().anyMatch(t -> t.startsWith("2>3")));
        assertEquals(1, a.circle.people().size());
    }
}
