package com.github.ozanaaslan.ts3jbridge.files;

import com.github.ozanaaslan.ts3jbridge.api.log.Logger;
import com.github.ozanaaslan.ts3jbridge.direct.Line;
import com.github.ozanaaslan.ts3jbridge.direct.Person;
import com.github.ozanaaslan.ts3jbridge.files.Transfer.State;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Sends and receives files. Offers and decisions go through TeamSpeak, the file itself over a direct connection:
 * <pre>
 *   Nova → Ben:  offer, name, size
 *   Ben  → Nova: (after Ben accepted) connects, "go from byte 0"
 *   Nova → Ben:  the bytes, then their SHA-256
 * </pre>
 * There is only one way to go on: the receiver connects again and says how much they have. So a pause simply ends
 * the connection, and a pause, a lost connection and a restart of TeamSpeak all work the same.
 *
 * <p>Other modules can have their own, with another way to talk and to connect.
 */
public final class Transfers {

    /** TeamSpeak and the direct connections, as far as they are needed here. */
    public interface World {
        /** The person with this {@link Person#uid()}, if they are on a server of the user now. */
        Optional<Person> find(String uid);

        void tell(Person to, String text);

        boolean blocks(Person who);

        void expect(String id, Person who, Consumer<Line> handler);

        void refuse(String id, Person who);

        void connect(String id, Person who, Consumer<Line> handler);

        /** Accepted transfers, for the next start. */
        void keep(List<String> lines);
    }

    private static final int PIECE = 128 * 1024;
    private static final int MOST_OFFERS = 30; // open ones of one person
    private static final int RETRY = 5;

    /** Something is wrong with the user's disk or file; trying again does not help. */
    private static final class DiskException extends IOException {
        private static final long serialVersionUID = 1L;

        DiskException(String message) {
            super(message);
        }
    }

    private final World world;
    private final Logger log;
    private final ScheduledExecutorService worker;
    private final SecureRandom random = new SecureRandom();
    private final Map<String, Transfer> transfers = java.util.Collections.synchronizedMap(new LinkedHashMap<>());
    private final Map<String, Consumer<Transfer>> receivers = new ConcurrentHashMap<>();
    private final List<Consumer<Transfer>> listeners = new CopyOnWriteArrayList<>();
    private volatile boolean closed;

    /** Bytes per second for all files together, 0 for no limit. */
    volatile long limit;
    private long freeAt;

    public Transfers(World world, Logger log, ScheduledExecutorService worker) {
        this.world = world;
        this.log = log;
        this.worker = worker;
        worker.scheduleWithFixedDelay(() -> safely(this::look), 1, 1, TimeUnit.SECONDS);
    }

    private void safely(Runnable what) {
        try {
            what.run();
        } catch (RuntimeException e) {
            log.warn("Files: {}", e.toString());
        }
    }

    private void later(Runnable what) {
        try {
            worker.execute(() -> safely(what));
        } catch (RejectedExecutionException e) {
            // the module is off
        }
    }

    List<Transfer> list() {
        synchronized (transfers) {
            return List.copyOf(transfers.values());
        }
    }

    /** Gets offers with this purpose; "" for all others. */
    public void onOffer(String purpose, Consumer<Transfer> handler) {
        if (handler == null) {
            receivers.remove(purpose);
        } else {
            receivers.put(purpose, handler);
        }
    }

    public Runnable onChange(Consumer<Transfer> listener) {
        listeners.add(listener);
        return () -> listeners.remove(listener);
    }

    private void changed(Transfer t) {
        listeners.forEach(l -> safely(() -> l.accept(t)));
    }

    // ---- what the user does

    public Transfer offer(Person to, Path file, String purpose, String note) throws IOException {
        if (!Files.isRegularFile(file)) {
            throw new IOException(file.getFileName() + " is not a file");
        }
        if (!Files.isReadable(file)) {
            throw new IOException(file.getFileName() + " cannot be read");
        }
        byte[] id = new byte[12];
        random.nextBytes(id);
        Transfer t = new Transfer(this, HexFormat.of().formatHex(id), true, to, Names.safe(file.getFileName().toString()), Files.size(file), purpose, note);
        t.file = file.toAbsolutePath();
        t.changed = Files.getLastModifiedTime(file).toMillis();
        later(() -> {
            transfers.put(t.key(), t);
            world.expect(t.id, to, line -> serve(t, line));
            sendOffer(t);
            log.info("Offered a file of {} to {}", Names.size(t.size), to.name());
            changed(t);
        });
        return t;
    }

    private void sendOffer(Transfer t) {
        t.next = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
        world.tell(t.who, "offer|" + t.id + "|" + t.size + "|" + t.purpose + "|" + text(t.name) + "|" + text(t.note));
    }

    void accept(Transfer t, Path target) {
        later(() -> {
            if (t.sending || t.state != State.OFFERED) {
                return;
            }
            try {
                Files.createDirectories(target.toAbsolutePath().getParent());
                long free = Files.getFileStore(target.toAbsolutePath().getParent()).getUsableSpace();
                if (free < t.size) {
                    t.problem = "Not enough space there: " + Names.size(free) + " free";
                    changed(t);
                    return; // the user can choose another folder
                }
            } catch (IOException e) {
                t.problem = "Cannot save there";
                changed(t);
                return;
            }
            t.file = target.toAbsolutePath();
            t.problem = "";
            t.state = State.WAITING;
            t.next = 0;
            keep();
            call(t);
            changed(t);
        });
    }

    void decline(Transfer t) {
        later(() -> {
            if (!t.sending && t.state == State.OFFERED) {
                end(t, State.DECLINED, "");
                world.tell(t.who, "no|" + t.id);
            }
        });
    }

    void pause(Transfer t, boolean pause) {
        later(() -> {
            if (t.state.isOver() || t.state == State.OFFERED || t.pausedHere == pause) {
                return;
            }
            t.pausedHere = pause;
            if (t.sending) {
                if (pause) {
                    world.refuse(t.id, t.who);
                } else {
                    world.expect(t.id, t.who, line -> serve(t, line));
                }
            }
            world.tell(t.who, (pause ? "pause|" : "go|") + t.id);
            settle(t);
            keep();
        });
    }

    /** After somebody paused or went on. */
    private void settle(Transfer t) {
        boolean pause = t.pausedHere || t.pausedThere;
        if (pause) {
            hangUp(t);
        }
        if (pause != (t.state == State.PAUSED)) {
            t.state = pause ? State.PAUSED : State.WAITING;
            t.tries = 0;
            t.next = 0;
            if (!pause && !t.sending) {
                call(t);
            }
        }
        t.problem = t.pausedHere ? "Paused" : t.pausedThere ? "Paused by " + name(t) : "";
        changed(t);
    }

    void cancel(Transfer t) {
        later(() -> {
            if (!t.state.isOver()) {
                world.tell(t.who, "stop|" + t.id);
                end(t, State.CANCELLED, "");
            }
        });
    }

    /** Takes what is over off the list. */
    void clear() {
        later(() -> {
            List<Transfer> over = list().stream().filter(t -> t.state.isOver()).toList();
            over.forEach(t -> transfers.remove(t.key()));
            over.forEach(this::changed);
        });
    }

    private static String name(Transfer t) {
        String clean = t.who.name().replaceAll("[\\p{Cntrl}\\p{Cf}]", "").strip();
        return clean.length() > 30 ? clean.substring(0, 30) + "..." : clean;
    }

    // ---- what arrives through TeamSpeak

    public void received(Person from, String text) {
        later(() -> {
            String[] p = text.split("\\|", -1);
            if (p.length < 2 || !p[1].matches("[A-Za-z0-9]{1,40}") || world.blocks(from)) {
                return;
            }
            Transfer t = transfers.get(from.uid() + "|" + p[1]);
            if (t != null) {
                t.who = from;
            }
            if (p[0].equals("offer")) {
                offered(from, p, t);
            } else if (p[0].equals("ask")) {
                world.tell(from, (t == null || t.state == State.CANCELLED || t.state == State.FAILED ? "stop|" : t.state == State.DONE ? "done|"
                        : t.state == State.DECLINED ? "no|" : t.state == State.OFFERED ? "seen|" : t.pausedHere ? "pause|" : "go|") + p[1]);
            } else if (t != null && !t.state.isOver()) {
                switch (p[0]) {
                    case "seen" -> {
                        if (t.sending && t.state == State.OFFERED) {
                            t.seen = true;
                            t.problem = "";
                            changed(t);
                        }
                    }
                    case "no" -> {
                        if (t.sending && t.state == State.OFFERED) {
                            end(t, State.DECLINED, name(t) + " declined");
                        }
                    }
                    case "stop" -> end(t, State.CANCELLED, "Cancelled by " + name(t));
                    case "pause", "go" -> {
                        if (t.state != State.OFFERED && t.pausedThere != p[0].equals("pause")) {
                            t.pausedThere = p[0].equals("pause");
                            settle(t);
                            keep();
                        }
                    }
                    case "done" -> {
                        if (t.sending && t.state != State.OFFERED) {
                            t.done = t.size;
                            end(t, State.DONE, "");
                        }
                    }
                    default -> { }
                }
            }
        });
    }

    private void offered(Person from, String[] p, Transfer known) {
        if (known != null) {
            if (!known.sending) {
                world.tell(from, (known.state == State.DECLINED ? "no|" : known.state == State.DONE ? "done|" : "seen|") + known.id);
            }
            return;
        }
        if (p.length != 6 || !p[2].matches("\\d{1,15}") || !p[3].matches("[a-z-]{0,20}")
                || list().stream().filter(t -> !t.sending && t.state == State.OFFERED && t.who.uid().equals(from.uid())).count() >= MOST_OFFERS) {
            return;
        }
        String note;
        String name;
        try {
            name = Names.safe(text64(p[4]));
            note = text64(p[5]);
        } catch (IllegalArgumentException e) {
            return;
        }
        Consumer<Transfer> receiver = receivers.getOrDefault(p[3], receivers.get(""));
        if (receiver == null) {
            return;
        }
        Transfer t = new Transfer(this, p[1], false, from, name, Long.parseLong(p[2]), p[3], note);
        transfers.put(t.key(), t);
        world.tell(from, "seen|" + t.id);
        log.info("{} offers a file of {}", from.name(), Names.size(t.size));
        safely(() -> receiver.accept(t));
        changed(t);
    }

    private static String text(String s) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }

    private static String text64(String s) {
        return new String(Base64.getUrlDecoder().decode(s), StandardCharsets.UTF_8);
    }

    // ---- once a second

    private void look() {
        long now = System.nanoTime();
        for (Transfer t : list()) {
            if (t.state.isOver()) {
                continue;
            }
            Optional<Person> there = world.find(t.who.uid());
            boolean came = there.isPresent() && !t.online;
            t.online = there.isPresent();
            there.ifPresent(p -> t.who = p);
            if (there.isPresent() && world.blocks(t.who)) {
                end(t, State.CANCELLED, "Blocked");
                continue;
            }
            String problem = t.problem;
            if (t.state == State.RUNNING) {
                double moved = t.done - t.before;
                t.rate = t.rate == 0 ? moved : 0.7 * t.rate + 0.3 * moved;
                t.before = t.done;
                changed(t);
                continue;
            }
            if (!t.online) {
                if (t.state != State.PAUSED) {
                    t.problem = "Waiting for " + name(t) + " to come online";
                }
            } else if (t.state == State.OFFERED) {
                if (t.sending && came) {
                    sendOffer(t);
                    t.problem = "";
                } else if (t.sending && !t.seen && now > t.next) {
                    t.problem = "No answer. " + name(t) + " needs ts3jbridge with the module Send Files";
                } else if (came) {
                    t.problem = "";
                }
            } else {
                if (came) { // something may have changed meanwhile
                    world.tell(t.who, "ask|" + t.id);
                    world.tell(t.who, (t.pausedHere ? "pause|" : "go|") + t.id);
                }
                if (t.state == State.WAITING && now >= t.next) {
                    if (t.sending) {
                        world.tell(t.who, "ask|" + t.id);
                        t.next = now + TimeUnit.SECONDS.toNanos(15);
                    } else {
                        call(t);
                    }
                }
                if (t.state == State.WAITING) {
                    t.problem = t.tries > 2 ? "Connecting again..." : "Connecting...";
                }
            }
            if (!problem.equals(t.problem)) {
                changed(t);
            }
        }
    }

    private void call(Transfer t) {
        if (world.find(t.who.uid()).isEmpty()) {
            return;
        }
        t.next = System.nanoTime() + TimeUnit.SECONDS.toNanos(Math.min(60, RETRY * (1L << Math.min(t.tries++, 4)) + 5));
        world.connect(t.id, t.who, line -> fetch(t, line));
    }

    // ---- over the direct connection, each on a thread of its own

    /** Whether this line may be used now; it takes the place of an older one. */
    private boolean begin(Transfer t, Line line) {
        try {
            return worker.submit(() -> {
                if (closed || t.state.isOver() || t.pausedHere || t.pausedThere && !t.sending) {
                    return false;
                }
                if (t.line != null) {
                    t.line.close();
                }
                t.line = line;
                t.pausedThere = false;
                t.state = State.RUNNING;
                t.problem = "";
                t.tries = 0;
                t.rate = 0;
                t.before = t.done;
                keep();
                changed(t);
                return true;
            }).get();
        } catch (Exception e) {
            return false;
        }
    }

    private void lost(Transfer t, Line line, IOException why) {
        later(() -> {
            if (t.line != line) {
                return; // ended on purpose, or the other thread was first
            }
            t.line = null;
            if (why instanceof DiskException) {
                world.tell(t.who, "stop|" + t.id);
                log.warn("A transfer failed: {}", why.getMessage());
                end(t, State.FAILED, why.getMessage());
            } else {
                log.info("The transfer with {} was interrupted", t.who.name());
                t.state = State.WAITING;
                t.problem = "Interrupted";
                t.next = System.nanoTime() + TimeUnit.SECONDS.toNanos(t.sending ? 15 : 2);
                changed(t);
            }
        });
        line.close(); // only now: the other thread fails because of it, with a worse reason
    }

    private static Thread daemon(String name, Runnable what) {
        Thread t = new Thread(what, name);
        t.setDaemon(true);
        t.start();
        return t;
    }

    private void hangUp(Transfer t) {
        Line line = t.line;
        t.line = null;
        if (line != null) {
            line.close();
        }
    }

    private void end(Transfer t, State state, String problem) {
        t.state = state;
        t.problem = problem;
        hangUp(t);
        if (t.sending) {
            world.refuse(t.id, t.who);
        } else if (state != State.DONE && t.file != null) {
            Path part = part(t);
            daemon("files-delete", () -> delete(part)); // the thread that wrote it lets go of it first
        }
        keep();
        changed(t);
    }

    private static void delete(Path part) {
        for (int i = 0; i < 20; i++) {
            try {
                Files.deleteIfExists(part);
                return;
            } catch (IOException e) {
                try {
                    Thread.sleep(100);
                } catch (InterruptedException stop) {
                    return;
                }
            }
        }
    }

    static Path part(Transfer t) {
        return t.file.resolveSibling(t.file.getFileName() + "." + t.id.substring(0, Math.min(8, t.id.length())) + ".part");
    }

    private static MessageDigest sha() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Reads what was sent before, for the checksum. */
    private static void skip(InputStream in, long bytes, MessageDigest sum) throws IOException {
        byte[] piece = new byte[PIECE];
        for (long left = bytes; left > 0; ) {
            int n = in.read(piece, 0, (int) Math.min(piece.length, left));
            if (n < 0) {
                throw new DiskException("The file is shorter than before");
            }
            sum.update(piece, 0, n);
            left -= n;
        }
    }

    /** The sender's side. */
    private void serve(Transfer t, Line line) {
        if (!begin(t, line)) {
            line.close();
            return;
        }
        try {
            byte[] go = line.read();
            long from = go.length == 9 && go[0] == 'G' ? ByteBuffer.wrap(go).getLong(1) : -1;
            if (from < 0 || from > t.size) {
                throw new IOException("Unknown message");
            }
            t.done = from;
            t.before = from;
            daemon("files-answers", () -> answers(t, line));
            MessageDigest sum = sha();
            try (InputStream in = open(t)) {
                skip(in, from, sum);
                byte[] piece = new byte[PIECE + 1];
                piece[0] = 'B';
                for (long left = t.size - from; left > 0; ) {
                    int n = read(in, piece, (int) Math.min(PIECE, left));
                    sum.update(piece, 1, n);
                    slow(n);
                    line.write(n == PIECE ? piece : Arrays.copyOf(piece, n + 1));
                    left -= n;
                }
                if (Files.getLastModifiedTime(t.file).toMillis() != t.changed) {
                    throw new DiskException("The file was changed after it was offered");
                }
            }
            line.write(message('H', sum.digest()));
        } catch (IOException e) {
            lost(t, line, e);
        }
    }

    private static InputStream open(Transfer t) throws IOException {
        try {
            if (Files.size(t.file) == t.size && Files.getLastModifiedTime(t.file).toMillis() == t.changed) {
                return Files.newInputStream(t.file);
            }
        } catch (IOException e) {
            throw new DiskException("The file is not there any more");
        }
        throw new DiskException("The file was changed after it was offered");
    }

    private static int read(InputStream in, byte[] piece, int most) throws IOException {
        int n;
        try {
            n = in.read(piece, 1, most);
        } catch (IOException e) {
            throw new DiskException("The file cannot be read any more");
        }
        if (n < 0) {
            throw new DiskException("The file was changed after it was offered");
        }
        return n;
    }

    /** What the receiver says meanwhile. */
    private void answers(Transfer t, Line line) {
        try {
            while (true) {
                byte[] m = line.read();
                if (m.length == 9 && m[0] == 'K') {
                    t.done = Math.max(0, Math.min(t.size, ByteBuffer.wrap(m).getLong(1)));
                } else if (m.length == 1 && m[0] == 'D') {
                    later(() -> {
                        if (t.line == line) {
                            t.done = t.size;
                            log.info("{} has received the file", t.who.name());
                            end(t, State.DONE, "");
                        }
                    });
                    return;
                }
            }
        } catch (IOException e) {
            lost(t, line, e);
        }
    }

    /** The receiver's side. */
    private void fetch(Transfer t, Line line) {
        if (!begin(t, line)) {
            line.close();
            return;
        }
        Path part = part(t);
        try {
            MessageDigest sum = sha();
            long have = have(part, t, sum);
            t.done = have;
            t.before = have;
            line.write(ByteBuffer.allocate(9).put((byte) 'G').putLong(have).array());
            byte[] theirs = null;
            try (OutputStream out = append(part)) {
                long told = System.nanoTime();
                while (theirs == null) {
                    byte[] m = line.read();
                    if (m.length > 0 && m[0] == 'B') {
                        if (have + m.length - 1 > t.size) {
                            throw new DiskException("More arrived than was offered");
                        }
                        write(out, m);
                        sum.update(m, 1, m.length - 1);
                        have += m.length - 1;
                        t.done = have;
                        long now = System.nanoTime();
                        if (now - told > 200_000_000L) {
                            told = now;
                            line.write(ByteBuffer.allocate(9).put((byte) 'K').putLong(have).array());
                        }
                    } else if (m.length == 33 && m[0] == 'H') {
                        theirs = Arrays.copyOfRange(m, 1, 33);
                    }
                }
            }
            if (have != t.size || !MessageDigest.isEqual(theirs, sum.digest())) {
                Files.deleteIfExists(part);
                if (++t.damaged > 1) {
                    throw new DiskException("The file arrived damaged");
                }
                throw new IOException("Damaged"); // once more from the beginning
            }
            Path target;
            synchronized (this) { // two files with the same name may finish together
                target = Names.free(t.file);
                Files.move(part, target);
            }
            Names.markAsForeign(target);
            worker.submit(() -> {
                if (t.line == line) {
                    t.line = null; // stays open until the other side knows
                    t.file = target;
                    log.info("Received the file from {}", t.who.name());
                    end(t, State.DONE, "");
                }
            }).get();
            line.write(new byte[] {'D'});
            Thread wait = daemon("files-end", () -> {
                try {
                    line.read();
                } catch (IOException e) {
                    // the sender hung up: it knows
                }
            });
            wait.join(10_000);
            line.close();
        } catch (IOException e) {
            lost(t, line, e);
        } catch (Exception e) {
            line.close(); // the module stops
        }
    }

    private static long have(Path part, Transfer t, MessageDigest sum) throws IOException {
        try {
            if (!Files.exists(part)) {
                return 0;
            }
            long have = Files.size(part);
            if (have > t.size) {
                Files.delete(part);
                return 0;
            }
            try (InputStream in = Files.newInputStream(part)) {
                skip(in, have, sum);
            }
            return have;
        } catch (IOException e) {
            throw new DiskException("Cannot save there");
        }
    }

    private static OutputStream append(Path part) throws IOException {
        try {
            return Files.newOutputStream(part, StandardOpenOption.CREATE, StandardOpenOption.APPEND, java.nio.file.LinkOption.NOFOLLOW_LINKS);
        } catch (IOException e) {
            throw new DiskException("Cannot save there");
        }
    }

    private static void write(OutputStream out, byte[] m) throws IOException {
        try {
            out.write(m, 1, m.length - 1);
        } catch (IOException e) {
            throw new DiskException("Cannot save it: is the disk full?");
        }
    }

    private static byte[] message(char type, byte[] data) {
        return ByteBuffer.allocate(1 + data.length).put((byte) type).put(data).array();
    }

    /** Keeps to the limit, for all files together. */
    private void slow(int bytes) throws IOException {
        long most = limit;
        if (most <= 0) {
            return;
        }
        long wait;
        synchronized (this) {
            long now = System.nanoTime();
            freeAt = Math.max(freeAt, now) + bytes * 1_000_000_000L / most;
            wait = freeAt - now;
        }
        try {
            TimeUnit.NANOSECONDS.sleep(wait);
        } catch (InterruptedException e) {
            throw new IOException(e);
        }
    }

    // ---- the next start

    private void keep() {
        if (!closed) {
            world.keep(list().stream().filter(t -> !t.state.isOver() && t.state != State.OFFERED).map(t -> String.join("|", t.id, t.sending ? "s" : "r",
                    text(t.who.uid()), text(t.who.name()), text(t.name), Long.toString(t.size), t.purpose, text(t.note), text(t.file.toString()),
                    Long.toString(t.changed), Long.toString(t.done), t.pausedHere ? "p" : "")).toList());
        }
    }

    void restore(List<String> lines) {
        later(() -> {
            for (String line : lines) {
                try {
                    String[] p = line.split("\\|", -1);
                    boolean sending = p[1].equals("s");
                    Person who = new Person(0, 0, text64(p[2]), text64(p[3]));
                    Transfer t = new Transfer(this, p[0], sending, who, text64(p[4]), Long.parseLong(p[5]), p[6], text64(p[7]));
                    t.file = Path.of(text64(p[8]));
                    t.changed = Long.parseLong(p[9]);
                    t.done = Long.parseLong(p[10]);
                    t.pausedHere = !p[11].isEmpty();
                    t.state = t.pausedHere ? State.PAUSED : State.WAITING;
                    t.problem = t.pausedHere ? "Paused" : "";
                    t.online = false;
                    t.before = t.done;
                    transfers.put(t.key(), t);
                    if (sending && !t.pausedHere) {
                        world.expect(t.id, who, l -> serve(t, l));
                    }
                    changed(t);
                } catch (RuntimeException e) {
                    log.warn("Could not go on with a transfer: {}", e.toString());
                }
            }
        });
    }

    /** Ends the connections; what was accepted goes on after the next start. */
    public void close() {
        try {
            worker.submit(() -> {
                keep();
                closed = true;
                list().forEach(this::hangUp);
            }).get(3, TimeUnit.SECONDS);
        } catch (Exception e) {
            log.debug("Files did not end in time: {}", e.toString());
        }
        worker.shutdownNow();
    }
}
