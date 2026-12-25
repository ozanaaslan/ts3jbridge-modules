package com.github.ozanaaslan.ts3jbridge.files;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.ozanaaslan.ts3jbridge.api.log.Logger;
import com.github.ozanaaslan.ts3jbridge.direct.Line;
import com.github.ozanaaslan.ts3jbridge.direct.Person;
import com.github.ozanaaslan.ts3jbridge.files.Transfer.State;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Two people in one process, with a network that can break. */
class TransfersTest {

    private static final Logger LOG = (Logger) Proxy.newProxyInstance(Logger.class.getClassLoader(), new Class<?>[] {Logger.class}, (p, m, a) -> null);

    @TempDir
    Path dir;
    private final Map<String, Peer> peers = new ConcurrentHashMap<>();
    private final List<Pipe> pipes = new CopyOnWriteArrayList<>();
    private volatile int damage; // so many pieces get a wrong byte

    private final class Pipe implements Line {
        final Person who;
        final ArrayBlockingQueue<byte[]> in = new ArrayBlockingQueue<>(4);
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
            byte[] copy = m.clone();
            if (m[0] == 'B' && damage > 0) {
                damage--;
                copy[5] ^= 1;
            }
            try {
                while (!other.in.offer(copy, 20, TimeUnit.MILLISECONDS)) {
                    if (closed) {
                        throw new IOException("closed");
                    }
                }
            } catch (InterruptedException e) {
                throw new IOException(e);
            }
        }

        @Override
        public byte[] read() throws IOException {
            try {
                while (!closed) {
                    byte[] m = in.poll(20, TimeUnit.MILLISECONDS);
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

    private final class Peer implements Transfers.World {
        final String name;
        final Map<String, Consumer<Line>> doors = new ConcurrentHashMap<>();
        final List<Transfer> offers = new CopyOnWriteArrayList<>();
        volatile boolean online = true;
        volatile String blocked = "";
        volatile List<String> kept = List.of();
        final Transfers files;

        Peer(String name) {
            this.name = name;
            files = new Transfers(this, LOG, Executors.newSingleThreadScheduledExecutor());
            files.onOffer("", offers::add);
            peers.put(name, this);
        }

        Person person() {
            return new Person(1, name.hashCode(), name, name);
        }

        @Override
        public Optional<Person> find(String uid) {
            Peer p = peers.get(uid);
            return online && p != null && p.online ? Optional.of(p.person()) : Optional.empty();
        }

        @Override
        public void tell(Person to, String text) {
            find(to.uid()).ifPresent(p -> peers.get(p.uid()).files.received(person(), text));
        }

        @Override
        public boolean blocks(Person who) {
            return who.uid().equals(blocked);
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
            Consumer<Line> door = find(who.uid()).isEmpty() ? null : peers.get(who.uid()).doors.get(name + id);
            if (door != null) {
                Pipe a = new Pipe(who);
                Pipe b = new Pipe(person());
                a.other = b;
                b.other = a;
                pipes.add(a);
                new Thread(() -> handler.accept(a)).start();
                new Thread(() -> door.accept(b)).start();
            }
        }

        @Override
        public void keep(List<String> lines) {
            kept = lines;
        }
    }

    @AfterEach
    void stop() {
        peers.values().forEach(p -> p.files.close());
    }

    private static void until(BooleanSupplier what) throws InterruptedException {
        for (int i = 0; i < 1500 && !what.getAsBoolean(); i++) {
            Thread.sleep(10);
        }
        assertTrue(what.getAsBoolean());
    }

    private Path file(String name, int size) throws IOException {
        byte[] data = new byte[size];
        new Random(size).nextBytes(data);
        return Files.write(dir.resolve(name), data);
    }

    private Path in() {
        return dir.resolve("in");
    }

    private void same(Path file, Transfer got) throws IOException {
        assertArrayEquals(Files.readAllBytes(file), Files.readAllBytes(got.file()));
        try (var all = Files.list(in())) {
            assertTrue(all.noneMatch(f -> f.toString().endsWith(".part")));
        }
    }

    @Test
    void nothingIsSentBeforeItIsAccepted() throws Exception {
        Peer a = new Peer("a");
        Peer b = new Peer("b");
        Path f = file("photo.png", 700_000);
        Transfer out = a.files.offer(b.person(), f, "", "hello");
        until(() -> b.offers.size() == 1);
        Transfer in = b.offers.get(0);
        assertEquals("photo.png", in.name());
        assertEquals("hello", in.note());
        Thread.sleep(1300);
        assertEquals(0, pipes.size());
        assertFalse(Files.exists(in()));
        in.accept(in());
        until(() -> out.state() == State.DONE && in.state() == State.DONE);
        same(f, in);
        a.files.offer(b.person(), f, "", ""); // the same name again: nothing is overwritten
        a.files.offer(b.person(), file("empty.txt", 0), "", "");
        until(() -> b.offers.size() == 3);
        b.offers.get(1).accept(in());
        b.offers.get(2).accept(in());
        until(() -> b.offers.stream().allMatch(t -> t.state() == State.DONE));
        assertEquals("photo (2).png", b.offers.get(1).file().getFileName().toString());
        assertEquals(0, Files.size(b.offers.get(2).file()));
        until(() -> a.kept.isEmpty() && b.kept.isEmpty());
    }

    @Test
    void decliningAndCancelling() throws Exception {
        Peer a = new Peer("a");
        Peer b = new Peer("b");
        Path f = file("big.bin", 3_000_000);
        Transfer no = a.files.offer(b.person(), f, "", "");
        until(() -> b.offers.size() == 1);
        b.offers.get(0).decline();
        until(() -> no.state() == State.DECLINED);
        a.files.limit = 1_000_000;
        Transfer out = a.files.offer(b.person(), f, "", "");
        until(() -> b.offers.size() == 2);
        b.offers.get(1).accept(in());
        until(() -> out.done() > 0);
        b.offers.get(1).cancel();
        until(() -> out.state() == State.CANCELLED);
        until(() -> in().toFile().list().length == 0);
        b.blocked = "a";
        a.files.offer(b.person(), f, "", "");
        Thread.sleep(300);
        assertEquals(2, b.offers.size());
    }

    @Test
    void bothCanPauseAndItGoesOnAfterInterruptions() throws Exception {
        Peer a = new Peer("a");
        Peer b = new Peer("b");
        a.files.limit = 1_500_000;
        Path f = file("big.bin", 3_000_000);
        Transfer out = a.files.offer(b.person(), f, "", "");
        until(() -> b.offers.size() == 1);
        Transfer in = b.offers.get(0);
        in.accept(in());
        until(() -> in.done() > 300_000);
        in.pause();
        until(() -> out.state() == State.PAUSED && in.state() == State.PAUSED);
        long at = in.done();
        out.pause(); // both now
        until(out::isPausedHere);
        in.resume();
        Thread.sleep(1500);
        assertEquals(State.PAUSED, in.state()); // the other one still pauses
        assertEquals(at, in.done(), 131072);
        out.resume();
        until(() -> in.state() == State.RUNNING && in.done() > at + 200_000);
        pipes.get(pipes.size() - 1).close(); // the network
        until(() -> in.state() == State.WAITING);
        a.files.limit = 0;
        until(() -> out.state() == State.DONE && in.state() == State.DONE);
        same(f, in);
        assertEquals(3, pipes.size());
    }

    @Test
    void goesOnAfterARestartAndRepairsDamage() throws Exception {
        Peer a = new Peer("a");
        Peer b = new Peer("b");
        a.files.limit = 1_000_000;
        Path f = file("big.bin", 1_500_000);
        a.files.offer(b.person(), f, "", "");
        until(() -> b.offers.size() == 1);
        b.offers.get(0).accept(in());
        until(() -> b.offers.get(0).done() > 300_000);
        a.files.close();
        b.files.close();
        List<String> ka = a.kept;
        List<String> kb = b.kept;
        assertEquals(1, ka.size());
        Thread.sleep(200); // until the old sender has noticed
        damage = 1;
        Peer a2 = new Peer("a");
        Peer b2 = new Peer("b");
        b2.online = false;
        a2.files.restore(ka);
        b2.files.restore(kb);
        Thread.sleep(1200);
        b2.online = true;
        until(() -> !b2.files.list().isEmpty() && b2.files.list().get(0).state() == State.DONE && a2.files.list().get(0).state() == State.DONE);
        same(f, b2.files.list().get(0));
        assertEquals(0, damage);
        assertEquals(3, pipes.size()); // before the restart, the damaged one, the good one
    }

    @Test
    void aChangedFileIsNotSent() throws Exception {
        Peer a = new Peer("a");
        Peer b = new Peer("b");
        Path f = file("x.bin", 1000);
        Transfer out = a.files.offer(b.person(), f, "", "");
        until(() -> b.offers.size() == 1);
        Files.write(f, new byte[1001]);
        b.offers.get(0).accept(in());
        until(() -> out.state() == State.FAILED && b.offers.get(0).state() == State.CANCELLED);
        assertTrue(out.problem().contains("changed"));
    }

    @Test
    void namesFromStrangers() {
        for (String bad : List.of("../../evil", "C:\\Windows\\x.dll", "a/b", "..", ".", "", " ", "x\u202egpj.exe", ".bashrc", "file:stream")) {
            String s = Names.safe(bad);
            assertFalse(s.isBlank() || s.startsWith(".") || s.matches(".*[/\\\\:\u202e].*"), s);
        }
        assertEquals("_CON.txt", Names.safe("CON.txt"));
        assertEquals("_nul", Names.safe("nul"));
        assertEquals("a", Names.safe("a. . "));
        assertTrue(Names.safe("x".repeat(500) + ".png").endsWith(".png"));
        assertTrue(Names.isProgram("Setup.EXE"));
        assertFalse(Names.isProgram("cat.png"));
        assertEquals("1.5 MB", Names.size(1_500_000));
        assertEquals("1.0 MB", Names.size(999_900));
    }
}
